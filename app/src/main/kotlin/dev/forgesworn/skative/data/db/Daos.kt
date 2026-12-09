package dev.forgesworn.skative.data.db

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Relation
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

/** A clip together with the source video it was trimmed from. */
data class ClipWithSource(
    @Embedded val clip: ClipEntity,
    @Relation(parentColumn = "sourceVideoId", entityColumn = "id")
    val source: SourceVideoEntity?,
)

/** Everything the bag and the clip screen need about one claim in a single read. */
data class ClaimWithMedia(
    @Embedded val claim: ClaimEntity,
    @Relation(entity = ClipEntity::class, parentColumn = "clipId", entityColumn = "id")
    val clip: ClipWithSource?,
    @Relation(parentColumn = "sessionId", entityColumn = "id")
    val session: SessionEntity?,
    /**
     * The spot the *claim* names, which is not always the session's (§20c).
     *
     * The map of the rider's tricks places a clip by its own tag, so the
     * screens have to be able to read the same thing: a clip with no spot in a
     * session that has one used to read as being at that park while the map
     * counted it under "no spot", and the two were describing the same clip.
     */
    @Relation(parentColumn = "spotId", entityColumn = "id")
    val spot: SpotEntity?,
)

@Dao
interface SourceVideoDao {
    /**
     * `@Upsert`, never `@Insert(REPLACE)`.
     *
     * `clips` cascades on `source_videos`, and a REPLACE is a DELETE followed
     * by an INSERT: re-registering a source video the device already held
     * would take every clip trimmed from it, and every claim's video with
     * them. Room's upsert inserts or *updates* -- the row is changed in place,
     * so nothing hanging off it is ever deleted.
     */
    @Upsert
    suspend fun upsert(source: SourceVideoEntity)

    @Query("SELECT * FROM source_videos WHERE sha256 = :sha256 LIMIT 1")
    suspend fun findBySha256(sha256: String): SourceVideoEntity?

    @Query("SELECT * FROM source_videos WHERE id = :id")
    suspend fun byId(id: String): SourceVideoEntity?

    /** Every source video, for [dev.forgesworn.skative.data.export.ScrapbookExporter]. */
    @Query("SELECT * FROM source_videos")
    suspend fun all(): List<SourceVideoEntity>

    /**
     * The "Your rolls" shelf (decisions-v0.2 §16): newest first, by when the
     * footage was filmed rather than when the row was written, which for a
     * roll is the Keep less its own length.
     */
    @Query("SELECT * FROM source_videos WHERE origin = :origin ORDER BY COALESCE(capturedAt, 0) DESC LIMIT :limit")
    fun observeByOrigin(origin: String, limit: Int): Flow<List<SourceVideoEntity>>

    @Query("DELETE FROM source_videos WHERE id = :id")
    suspend fun delete(id: String)

    /**
     * Where the file behind a source video is now (decisions-v0.2 §25m).
     *
     * One column rather than an entity-shaped write, because everything else
     * about the row is evidence: the sha256 §3's distinctness and §4's
     * evidence rest on describes the bytes that were kept, and those bytes do
     * not change when a take is copied into the rider's gallery or when the
     * clip's own file turns out to be the take itself.
     */
    @Query("UPDATE source_videos SET contentUri = :contentUri WHERE id = :id")
    suspend fun setContentUri(id: String, contentUri: String?)

    /**
     * Source rows nothing was ever trimmed out of, or nothing is any more.
     *
     * The input to [dev.forgesworn.skative.data.ScrapbookRepository.removeDeadSources].
     * An imported video is registered only alongside the clip cut from it, so
     * a row with no clips is the remains of a deleted one; a roll is
     * registered on its own and is the rider's library until they say
     * otherwise, which is why the sweep asks about its file before touching
     * it rather than reading anything off this query.
     */
    @Query("SELECT * FROM source_videos WHERE id NOT IN (SELECT sourceVideoId FROM clips)")
    suspend fun withoutClips(): List<SourceVideoEntity>

    /**
     * To sort (decisions-v0.2 §38b): the quick keeps nothing has been done
     * with yet, newest first.
     *
     * "Sorted" is read off what the rider did rather than stored: a clip cut
     * from the take is it tagged, a train built from it is it used, and a
     * discard removes the row. So there is no second flag to keep in step
     * with the clips table, and no way for a save that died half way to leave
     * a take marked sorted with nothing to show for it.
     */
    @Query(
        "SELECT * FROM source_videos WHERE quickKeepRoll IS NOT NULL " +
            "AND id NOT IN (SELECT sourceVideoId FROM clips) " +
            "AND id NOT IN (SELECT sourceVideoId FROM trains) " +
            "ORDER BY COALESCE(capturedAt, 0) DESC",
    )
    fun observeToSort(): Flow<List<SourceVideoEntity>>

    /** [observeToSort]'s ids, once: what the §25m sweep must leave alone (§38c). */
    @Query(
        "SELECT id FROM source_videos WHERE quickKeepRoll IS NOT NULL " +
            "AND id NOT IN (SELECT sourceVideoId FROM clips) " +
            "AND id NOT IN (SELECT sourceVideoId FROM trains)",
    )
    suspend fun toSortIds(): List<String>

    /**
     * The trick of the newest claim cut from [sourceVideoId], if any (§38b's
     * "tag several as the same trick": the next take opens on the trick the
     * rider just tagged the last one as).
     */
    @Query(
        "SELECT claims.trickId FROM claims JOIN clips ON claims.clipId = clips.id " +
            "WHERE clips.sourceVideoId = :sourceVideoId ORDER BY claims.claimedAt DESC LIMIT 1",
    )
    suspend fun latestTrickCutFrom(sourceVideoId: String): String?
}

@Dao
interface ClipDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(clip: ClipEntity)

    @Update
    suspend fun update(clip: ClipEntity)

    @Query("SELECT * FROM clips ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<ClipEntity>>

    @Query("SELECT * FROM clips WHERE id = :id")
    suspend fun byId(id: String): ClipEntity?

    @Query("DELETE FROM clips WHERE id = :id")
    suspend fun delete(id: String)

    /** Every clip, for [dev.forgesworn.skative.data.export.ScrapbookExporter]. */
    @Query("SELECT * FROM clips")
    suspend fun all(): List<ClipEntity>

    /** How many clips are still cut from this source, which is what decides whether it stays. */
    @Query("SELECT COUNT(*) FROM clips WHERE sourceVideoId = :sourceVideoId")
    suspend fun countForSource(sourceVideoId: String): Int
}

@Dao
interface SessionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(session: SessionEntity)

    @Query("SELECT * FROM sessions ORDER BY date DESC, createdAt DESC")
    fun observeAll(): Flow<List<SessionEntity>>

    /**
     * The sessions filed under one date, newest first.
     *
     * Ordered because a caller that takes the first of them is choosing one --
     * "the session the rider is in right now", for the friend they have just
     * scanned (§5) -- and an unordered query made that an arbitrary one of
     * the day's sessions, differently on different days.
     */
    @Query("SELECT * FROM sessions WHERE date = :date ORDER BY createdAt DESC, id DESC")
    suspend fun onDate(date: String): List<SessionEntity>

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun byId(id: String): SessionEntity?

    /**
     * Capture times of the source videos behind every clip claimed in a
     * session, which is what [dev.forgesworn.skative.core.SessionGrouper] needs
     * to decide whether a new clip joins it.
     */
    @Query(
        """
        SELECT claims.sessionId AS sessionId, claims.performedAt AS capturedAt
        FROM claims
        WHERE claims.sessionId IN (:sessionIds)
        """,
    )
    suspend fun captureTimes(sessionIds: List<String>): List<SessionCaptureTime>

    /** Sessions that named a spot before spots were records: the migration's input. */
    @Query("SELECT * FROM sessions WHERE spotName IS NOT NULL AND spotName != ''")
    suspend fun withSpotName(): List<SessionEntity>

    /** Every session, for [dev.forgesworn.skative.data.export.ScrapbookExporter]. */
    @Query("SELECT * FROM sessions")
    suspend fun all(): List<SessionEntity>

    /** Sessions on any of these dates: the candidates for moving a clip into. */
    @Query("SELECT * FROM sessions WHERE date IN (:dates) ORDER BY date DESC, createdAt DESC")
    suspend fun onDates(dates: List<String>): List<SessionEntity>

    /**
     * Drops a session that has nothing left in it.
     *
     * A session is a grouping, not a thing the rider made: one whose last
     * claim has been deleted is a dated, empty heading on the scrapbook that
     * nothing will ever fill again, and which the next clip filmed that
     * afternoon will not join because [dev.forgesworn.skative.core.SessionGrouper]
     * groups on the capture times of the claims in it.
     */
    @Query("DELETE FROM sessions WHERE id = :id")
    suspend fun delete(id: String)
}

data class SessionCaptureTime(val sessionId: String, val capturedAt: Long)

@Dao
interface SpotDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(spot: SpotEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(spots: List<SpotEntity>)

    @Query("SELECT * FROM spots ORDER BY name")
    fun observeAll(): Flow<List<SpotEntity>>

    @Query("SELECT * FROM spots WHERE id = :id")
    fun observeById(id: String): Flow<SpotEntity?>

    @Query("SELECT * FROM spots WHERE id = :id")
    suspend fun byId(id: String): SpotEntity?

    /**
     * The de-dupe lookup behind [dev.forgesworn.skative.data.ScrapbookRepository.spotIdFor],
     * so it matches the way a rider types.
     *
     * `COLLATE NOCASE` because "Mile End" and "mile end" are one spot to
     * everyone but SQLite, and the comparison being case-sensitive was how a
     * rider ended up with the same park three times in their directory --
     * three ids, their claims split between them, and each one only holding
     * part of the count.
     */
    @Query("SELECT * FROM spots WHERE name = :name COLLATE NOCASE LIMIT 1")
    suspend fun byName(name: String): SpotEntity?

    @Query("SELECT COUNT(*) FROM spots")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM spots WHERE seedVersion IS NOT NULL")
    fun observeSeededCount(): Flow<Int>

    /**
     * The seeded shops, counted apart from the parks (§12 "Shops").
     *
     * Two numbers rather than one because they come from two files and one of
     * them may not have shipped yet: "2,684 spots" cannot tell a rider whether
     * the shops directory is in this build, and "0 shops" can.
     */
    @Query("SELECT COUNT(*) FROM spots WHERE seedVersion IS NOT NULL AND kind = :kind")
    fun observeSeededCountOfKind(kind: String): Flow<Int>

    /**
     * The same for a group of kinds: the builders and suppliers of §13 ship in
     * a third file, and About has to be able to say "0 businesses" when that
     * file has not landed in this APK yet.
     */
    @Query("SELECT COUNT(*) FROM spots WHERE seedVersion IS NOT NULL AND kind IN (:kinds)")
    fun observeSeededCountOfKinds(kinds: List<String>): Flow<Int>

    /**
     * Which rows a seed upgrade may rewrite, without pulling every column
     * along.
     *
     * `hasRecord` joins in whether any kind 30581 has ever been received for
     * the spot: once one has, the row's values are the merge's business and
     * not the seed's ([dev.forgesworn.skative.data.SpotSeedPlan]).
     */
    @Query(
        """
        SELECT s.id AS id,
               s.seedVersion AS seedVersion,
               s.editedLocally AS editedLocally,
               EXISTS(SELECT 1 FROM spot_records r WHERE r.spotId = s.id) AS hasRecord
        FROM spots s
        """,
    )
    suspend fun seedState(): List<SpotSeedState>

    /**
     * The geohashes of the spots this rider actually uses: ones they have
     * edited, and ones they have landed a clip at. What the Spots
     * subscription watches, as against the couple of thousand seeded parks it
     * would be pointless to watch.
     */
    @Query(
        """
        SELECT geohash FROM spots
        WHERE geohash IS NOT NULL
          AND (editedLocally = 1 OR id IN (SELECT spotId FROM claims WHERE spotId IS NOT NULL))
        """,
    )
    suspend fun riderRegionGeohashes(): List<String>

    /**
     * The spot ids inside a set of region prefixes.
     *
     * An ownership claim carries no geohash -- it is an attestation about a
     * spot id, not a place -- so "claims near me" has to be spelled as the ids
     * of the spots that are near me, capped at what one relay filter should be
     * asked to carry.
     */
    @Query("SELECT id FROM spots WHERE geohash IS NOT NULL AND substr(geohash, 1, 4) IN (:regions) LIMIT :limit")
    suspend fun idsInRegions(regions: List<String>, limit: Int): List<String>

    /**
     * The precision-8 geohashes of the spots the rider actually uses, for the
     * Events subscription's "at my parks" filter (§13).
     *
     * A geohash rather than an id because `#spot` is not a tag any relay
     * indexes; `g` is, and §13 already puts the spot's own precision-8 value
     * on every Skative event.
     */
    @Query(
        """
        SELECT geohash FROM spots
        WHERE geohash IS NOT NULL
          AND (editedLocally = 1 OR id IN (SELECT spotId FROM claims WHERE spotId IS NOT NULL))
        LIMIT :limit
        """,
    )
    suspend fun riderSpotGeohashes(limit: Int): List<String>

    /**
     * The ids of the spots the rider actually uses -- edited, or landed a clip
     * at (§13).
     *
     * The id version of [riderRegionGeohashes], because an event names a spot
     * id and a spot with no location still runs jams.
     */
    @Query(
        """
        SELECT id FROM spots
        WHERE editedLocally = 1 OR id IN (SELECT spotId FROM claims WHERE spotId IS NOT NULL)
        LIMIT :limit
        """,
    )
    suspend fun riderSpotIds(limit: Int): List<String>

    /** Every spot, for [dev.forgesworn.skative.data.export.ScrapbookExporter]. */
    @Query("SELECT * FROM spots")
    suspend fun all(): List<SpotEntity>
}

/** What a seed upgrade needs to know about a row it may be about to rewrite. */
data class SpotSeedState(
    val id: String,
    val seedVersion: Int?,
    val editedLocally: Boolean,
    /** Whether any community or owner record has been received for this spot. */
    val hasRecord: Boolean = false,
)

@Dao
interface SpotRecordDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: SpotRecordEntity)

    @Query("SELECT * FROM spot_records WHERE spotId = :spotId ORDER BY createdAt DESC")
    fun observeForSpot(spotId: String): Flow<List<SpotRecordEntity>>

    @Query("SELECT * FROM spot_records WHERE spotId = :spotId ORDER BY createdAt DESC")
    suspend fun forSpot(spotId: String): List<SpotRecordEntity>

    @Query("SELECT * FROM spot_records WHERE spotId = :spotId AND authorPubkey = :author")
    suspend fun byAuthor(spotId: String, author: String): SpotRecordEntity?

    @Query("DELETE FROM spot_records WHERE spotId = :spotId AND authorPubkey = :author")
    suspend fun delete(spotId: String, author: String)
}

@Dao
interface SpotFlagReplyDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(reply: SpotFlagReplyEntity)

    @Query("SELECT * FROM spot_flag_replies WHERE spotId = :spotId ORDER BY createdAt")
    fun observeForSpot(spotId: String): Flow<List<SpotFlagReplyEntity>>

    @Query("SELECT * FROM spot_flag_replies WHERE id = :id")
    suspend fun byId(id: String): SpotFlagReplyEntity?

    @Query("DELETE FROM spot_flag_replies WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface SpotOwnerDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(owner: SpotOwnerEntity)

    @Query("SELECT * FROM spot_owners WHERE spotId = :spotId")
    fun observeForSpot(spotId: String): Flow<List<SpotOwnerEntity>>

    @Query("SELECT * FROM spot_owners WHERE spotId = :spotId")
    suspend fun forSpot(spotId: String): List<SpotOwnerEntity>

    /**
     * Every verified owner on the device.
     *
     * The Events list needs "is this author the owner of the spot this event
     * is at" for a screenful of events at once (§13's "Official" mark), and
     * the whole table is a handful of rows -- one query beats one per event.
     */
    @Query("SELECT * FROM spot_owners")
    fun observeAllOwners(): Flow<List<SpotOwnerEntity>>

    /** Every verified owner's key, for the `#p` filter the badge subscribes with (§13a). */
    @Query("SELECT DISTINCT pubkey FROM spot_owners")
    suspend fun allPubkeys(): List<String>

    /** Every verified owner on the device, read once: §17's `verifiedOwners` map. */
    @Query("SELECT * FROM spot_owners")
    suspend fun allOwners(): List<SpotOwnerEntity>

    /** One owner's row, so a revocation can be weighed against the claim it answers. */
    @Query("SELECT * FROM spot_owners WHERE spotId = :spotId AND pubkey = :pubkey LIMIT 1")
    suspend fun owner(spotId: String, pubkey: String): SpotOwnerEntity?

    @Query("DELETE FROM spot_owners WHERE spotId = :spotId AND pubkey = :pubkey")
    suspend fun delete(spotId: String, pubkey: String)
}

@Dao
interface SpotFlagDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(flag: SpotFlagEntity)

    @Query("SELECT * FROM spot_flags WHERE spotId = :spotId ORDER BY createdAt DESC")
    fun observeForSpot(spotId: String): Flow<List<SpotFlagEntity>>

    @Query("SELECT * FROM spot_flags ORDER BY createdAt DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<SpotFlagEntity>>

    @Query("SELECT * FROM spot_flags WHERE id = :id")
    suspend fun byId(id: String): SpotFlagEntity?

    @Query("DELETE FROM spot_flags WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface MyReportDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(report: MyReportEntity)

    @Query("SELECT * FROM my_reports WHERE id = :id")
    suspend fun byId(id: String): MyReportEntity?

    @Query("SELECT * FROM my_reports WHERE authorPubkey = :author ORDER BY createdAt DESC")
    fun observeBy(author: String): Flow<List<MyReportEntity>>

    /**
     * Records the id of the kind 1984 that went out. Returns how many rows it
     * changed: 0 means the rider withdrew the report while it was in flight,
     * and the event just published still has to be taken down.
     */
    @Query("UPDATE my_reports SET eventId = :eventId WHERE id = :id")
    suspend fun setEventId(id: String, eventId: String): Int

    @Query("DELETE FROM my_reports WHERE id = :id")
    suspend fun delete(id: String)

    /** The rider's existing report on an item (address, or event id when it has none): one per reporter per item. */
    @Query(
        "SELECT * FROM my_reports WHERE authorPubkey = :author AND " +
            "(targetAddress = :key OR (targetAddress IS NULL AND targetEventId = :key)) ORDER BY createdAt DESC LIMIT 1",
    )
    suspend fun byItem(author: String, key: String): MyReportEntity?

    /** The rider's existing account-only report on [target]. */
    @Query(
        "SELECT * FROM my_reports WHERE authorPubkey = :author AND targetPubkey = :target AND " +
            "targetAddress IS NULL AND targetEventId IS NULL ORDER BY createdAt DESC LIMIT 1",
    )
    suspend fun byAccount(author: String, target: String): MyReportEntity?

    /** How many reports [author] has made about [target] since [sinceMs]. */
    @Query("SELECT COUNT(*) FROM my_reports WHERE authorPubkey = :author AND targetPubkey = :target AND createdAt >= :sinceMs")
    suspend fun countAbout(author: String, target: String, sinceMs: Long): Int

    /** The rider's report that a second-look request from [sender] may be about: by its id or by the item. */
    @Query(
        "SELECT * FROM my_reports WHERE authorPubkey = :me AND targetPubkey = :sender AND " +
            "(id = :id OR targetAddress = :key OR (targetAddress IS NULL AND targetEventId = :key)) " +
            "ORDER BY createdAt DESC LIMIT 1",
    )
    suspend fun forSecondLook(me: String, sender: String, id: String, key: String): MyReportEntity?

    @Query("UPDATE my_reports SET secondLookAt = :at WHERE id = :id")
    suspend fun setSecondLookAt(id: String, at: Long): Int
}

@Dao
interface ReportSeenDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: ReportSeenEntity)

    @Query("SELECT * FROM reports_seen WHERE owner = :owner AND id = :id")
    suspend fun byId(owner: String, id: String): ReportSeenEntity?

    /** Every report seen for [owner]: the filter's input. */
    @Query("SELECT * FROM reports_seen WHERE owner = :owner")
    fun observeAll(owner: String): Flow<List<ReportSeenEntity>>

    @Query("SELECT * FROM reports_seen WHERE owner = :owner")
    suspend fun all(owner: String): List<ReportSeenEntity>

    /** The live reports on one item, for the reported rider's own page. */
    @Query("SELECT * FROM reports_seen WHERE owner = :owner AND itemKey = :itemKey AND withdrawn = 0 ORDER BY createdAt DESC")
    fun observeForItem(owner: String, itemKey: String): Flow<List<ReportSeenEntity>>

    /** Who made the public (not private) reports [owner] holds that have not been withdrawn: whose kind 5 matters. */
    @Query("SELECT DISTINCT reporterPubkey FROM reports_seen WHERE owner = :owner AND isPrivate = 0 AND withdrawn = 0")
    suspend fun publicReporters(owner: String): List<String>

    @Query("SELECT DISTINCT reporterPubkey FROM reports_seen WHERE owner = :owner AND isPrivate = 0 AND withdrawn = 0")
    fun observePublicReporters(owner: String): Flow<List<String>>

    @Query("SELECT COUNT(*) FROM reports_seen WHERE owner = :owner AND reporterPubkey = :reporter")
    suspend fun countFrom(owner: String, reporter: String): Int

    @Query("DELETE FROM reports_seen WHERE owner = :owner AND id = :id")
    suspend fun delete(owner: String, id: String)

    /** The 90-day sweep: reports whose own time ([createdAt], the sender's) or whose arrival ([receivedAt]) is before [cutoffSeconds]: a far-future time must not keep one for ever. */
    @Query("DELETE FROM reports_seen WHERE createdAt < :cutoffSeconds OR (receivedAt > 0 AND receivedAt / 1000 < :cutoffSeconds)")
    suspend fun pruneOlderThan(cutoffSeconds: Long): Int
}

@Dao
interface SeenPubkeyDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(row: SeenPubkeyEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllIgnore(rows: List<SeenPubkeyEntity>)

    @Query("SELECT firstSeenAt FROM seen_pubkeys WHERE pubkey = :pubkey")
    suspend fun firstSeen(pubkey: String): Long?

    /** When each reporter [owner] has heard from was first seen. Small: only pubkeys that appear in a report. */
    @Query(
        "SELECT * FROM seen_pubkeys WHERE pubkey IN " +
            "(SELECT DISTINCT reporterPubkey FROM reports_seen WHERE owner = :owner)",
    )
    fun observeReporters(owner: String): Flow<List<SeenPubkeyEntity>>
}

@Dao
interface ReportOverrideDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: ReportOverrideEntity)

    @Query("SELECT * FROM report_overrides WHERE owner = :owner AND itemKey = :itemKey")
    suspend fun byKey(owner: String, itemKey: String): ReportOverrideEntity?

    @Query("SELECT * FROM report_overrides WHERE owner = :owner")
    fun observeAll(owner: String): Flow<List<ReportOverrideEntity>>

    @Query("DELETE FROM report_overrides WHERE owner = :owner AND itemKey = :itemKey")
    suspend fun delete(owner: String, itemKey: String)

    /** Overrides whose item no longer has any report behind it. */
    @Query(
        "DELETE FROM report_overrides WHERE NOT EXISTS " +
            "(SELECT 1 FROM reports_seen WHERE reports_seen.owner = report_overrides.owner " +
            "AND reports_seen.itemKey = report_overrides.itemKey)",
    )
    suspend fun pruneOrphans(): Int
}

@Dao
interface ReporterStrikeDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: ReporterStrikeEntity)

    @Query("SELECT * FROM reporter_strikes WHERE owner = :owner AND reporterPubkey = :reporter")
    suspend fun byReporter(owner: String, reporter: String): ReporterStrikeEntity?

    @Query("SELECT * FROM reporter_strikes WHERE owner = :owner AND strikes > 0")
    fun observeAll(owner: String): Flow<List<ReporterStrikeEntity>>

    @Query("DELETE FROM reporter_strikes WHERE owner = :owner AND reporterPubkey = :reporter")
    suspend fun delete(owner: String, reporter: String)
}

@Dao
interface TrickSuggestionDao {
    /** Returns -1 when this rider already holds a row with this id and direction: a duplicate delivery. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(row: TrickSuggestionEntity): Long

    @Query("SELECT * FROM trick_suggestions WHERE ownerPubkey = :owner AND direction = :direction AND id = :id")
    suspend fun byKey(owner: String, direction: String, id: String): TrickSuggestionEntity?

    /** What a friend has suggested and the rider has not yet dismissed or landed, newest first. */
    @Query(
        "SELECT * FROM trick_suggestions WHERE ownerPubkey = :owner AND direction = 'IN' AND sport = :sport " +
            "AND state IN ('NEW', 'TAKEN') ORDER BY createdAt DESC, id",
    )
    fun observeOpenIncoming(owner: String, sport: String): Flow<List<TrickSuggestionEntity>>

    /** What the rider has suggested to one friend, newest first. */
    @Query(
        "SELECT * FROM trick_suggestions WHERE ownerPubkey = :owner AND direction = 'OUT' AND otherPubkey = :friend " +
            "ORDER BY createdAt DESC, id",
    )
    fun observeSentTo(owner: String, friend: String): Flow<List<TrickSuggestionEntity>>

    /** Waiting suggestions to one friend made at or after [since] (seconds): older ones have stopped counting. */
    @Query(
        "SELECT COUNT(*) FROM trick_suggestions WHERE ownerPubkey = :owner AND direction = 'OUT' " +
            "AND otherPubkey = :friend AND state = 'SENT' AND createdAt >= :since",
    )
    suspend fun waitingCount(owner: String, friend: String, since: Long): Int

    @Query(
        "SELECT COUNT(*) FROM trick_suggestions WHERE ownerPubkey = :owner AND direction = 'OUT' " +
            "AND otherPubkey = :friend AND state = 'SENT' AND createdAt >= :since",
    )
    fun observeWaitingCount(owner: String, friend: String, since: Long): Flow<Int>

    /** A waiting suggestion to this friend for exactly this variant, if there is one. */
    @Query(
        "SELECT * FROM trick_suggestions WHERE ownerPubkey = :owner AND direction = 'OUT' AND otherPubkey = :friend " +
            "AND sport = :sport AND trickId = :trickId AND contextId = :contextId AND modifierIds = :modifierIds " +
            "AND state = 'SENT' AND createdAt >= :since LIMIT 1",
    )
    suspend fun waitingFor(
        owner: String,
        friend: String,
        sport: String,
        trickId: String,
        contextId: String,
        modifierIds: String,
        since: Long,
    ): TrickSuggestionEntity?

    /** The rider's open incoming suggestions for exactly this variant, whoever sent them. */
    @Query(
        "SELECT * FROM trick_suggestions WHERE ownerPubkey = :owner AND direction = 'IN' AND sport = :sport " +
            "AND trickId = :trickId AND contextId = :contextId AND modifierIds = :modifierIds " +
            "AND state IN ('NEW', 'TAKEN') ORDER BY createdAt",
    )
    suspend fun openIncomingFor(
        owner: String,
        sport: String,
        trickId: String,
        contextId: String,
        modifierIds: String,
    ): List<TrickSuggestionEntity>

    /** Only moves a row that is in one of [from], and says whether it moved. */
    @Query("UPDATE trick_suggestions SET state = :to WHERE ownerPubkey = :owner AND direction = :direction AND id = :id AND state IN (:from)")
    suspend fun move(owner: String, direction: String, id: String, from: List<String>, to: String): Int

    @Query(
        "UPDATE trick_suggestions SET state = 'LANDED', landedAt = :at " +
            "WHERE ownerPubkey = :owner AND direction = :direction AND id = :id AND state IN (:from)",
    )
    suspend fun markLanded(owner: String, direction: String, id: String, from: List<String>, at: Long): Int

    @Query("DELETE FROM trick_suggestions WHERE ownerPubkey = :owner AND direction = :direction AND id = :id")
    suspend fun delete(owner: String, direction: String, id: String)
}

@Dao
interface TutorialLinkDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: TutorialLinkEntity)

    @Query("SELECT * FROM tutorial_links WHERE ownerPubkey = :owner AND fromPubkey = :from AND id = :id")
    suspend fun byKey(owner: String, from: String, id: String): TutorialLinkEntity?

    /** Everything saved or received for one trick, in any variant: the trick page's Tutorials. */
    @Query("SELECT * FROM tutorial_links WHERE ownerPubkey = :owner AND sport = :sport AND trickId = :trickId")
    fun observeForTrick(owner: String, sport: String, trickId: String): Flow<List<TutorialLinkEntity>>

    /** Everything for a sport, for the "Tutorial" chip on a suggestion. */
    @Query("SELECT * FROM tutorial_links WHERE ownerPubkey = :owner AND sport = :sport")
    fun observeForSport(owner: String, sport: String): Flow<List<TutorialLinkEntity>>

    /** The rider's own save of this link for exactly this variant, if there is one. */
    @Query(
        "SELECT * FROM tutorial_links WHERE ownerPubkey = :owner AND fromPubkey = '' AND url = :url " +
            "AND sport = :sport AND trickId = :trickId AND contextId = :contextId AND modifierIds = :modifierIds LIMIT 1",
    )
    suspend fun ownFor(
        owner: String,
        url: String,
        sport: String,
        trickId: String,
        contextId: String,
        modifierIds: String,
    ): TutorialLinkEntity?

    /** How many rows this friend has shared with [owner]: the cap on a stranger-sized flood. */
    @Query("SELECT COUNT(*) FROM tutorial_links WHERE ownerPubkey = :owner AND fromPubkey = :from")
    suspend fun countFrom(owner: String, from: String): Int

    @Query("DELETE FROM tutorial_links WHERE ownerPubkey = :owner AND fromPubkey = :from AND id = :id")
    suspend fun delete(owner: String, from: String, id: String): Int

    // ---- tombstones: a friend withdrew this `d` at this time -----------------

    @Query("SELECT * FROM tutorial_link_tombstones WHERE ownerPubkey = :owner AND fromPubkey = :from AND id = :id")
    suspend fun tombstone(owner: String, from: String, id: String): TutorialLinkTombstoneEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putTombstone(row: TutorialLinkTombstoneEntity)

    @Query("DELETE FROM tutorial_link_tombstones WHERE ownerPubkey = :owner AND fromPubkey = :from AND id = :id")
    suspend fun deleteTombstone(owner: String, from: String, id: String): Int

    @Query("SELECT COUNT(*) FROM tutorial_link_tombstones WHERE ownerPubkey = :owner AND fromPubkey = :from")
    suspend fun tombstonesFrom(owner: String, from: String): Int

    /** Forgets the tombstones this phone recorded before [before] (seconds), for every sender of [owner]. */
    @Query("DELETE FROM tutorial_link_tombstones WHERE ownerPubkey = :owner AND recordedAt < :before")
    suspend fun pruneTombstones(owner: String, before: Long): Int

    /** Keeps only the [keep] most recently recorded tombstones of one sender. */
    @Query(
        "DELETE FROM tutorial_link_tombstones WHERE ownerPubkey = :owner AND fromPubkey = :from AND id NOT IN (" +
            "SELECT id FROM tutorial_link_tombstones WHERE ownerPubkey = :owner AND fromPubkey = :from " +
            "ORDER BY recordedAt DESC, id LIMIT :keep)",
    )
    suspend fun trimTombstones(owner: String, from: String, keep: Int): Int

    /**
     * The rider's own saves, for the export: received rows are other riders'
     * words and are left out of the backup, here in the query rather than
     * further along where somebody could forget.
     */
    @Query("SELECT * FROM tutorial_links WHERE fromPubkey = ''")
    suspend fun all(): List<TutorialLinkEntity>
}

@Dao
interface TutorialVideoDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: TutorialVideoEntity)

    @Query("SELECT * FROM tutorial_videos WHERE ownerPubkey = :owner AND fromPubkey = :from AND id = :id")
    suspend fun byKey(owner: String, from: String, id: String): TutorialVideoEntity?

    /** One tutorial, for the player: gone (withdrawn, deleted) it is null. */
    @Query("SELECT * FROM tutorial_videos WHERE ownerPubkey = :owner AND fromPubkey = :from AND id = :id")
    fun observeByKey(owner: String, from: String, id: String): Flow<TutorialVideoEntity?>

    /** Everything uploaded or received for one trick, in any variant: the trick page's Tutorials. */
    @Query("SELECT * FROM tutorial_videos WHERE ownerPubkey = :owner AND sport = :sport AND trickId = :trickId")
    fun observeForTrick(owner: String, sport: String, trickId: String): Flow<List<TutorialVideoEntity>>

    /** Everything for a sport, for the "Tutorial" chip on a suggestion. */
    @Query("SELECT * FROM tutorial_videos WHERE ownerPubkey = :owner AND sport = :sport")
    fun observeForSport(owner: String, sport: String): Flow<List<TutorialVideoEntity>>

    /** Every row a friend shared with [owner], for tidying the cache when a friend goes. */
    @Query("SELECT * FROM tutorial_videos WHERE ownerPubkey = :owner AND fromPubkey != ''")
    suspend fun received(owner: String): List<TutorialVideoEntity>

    /** How many rows this friend has shared with [owner]: the cap on a stranger-sized flood. */
    @Query("SELECT COUNT(*) FROM tutorial_videos WHERE ownerPubkey = :owner AND fromPubkey = :from")
    suspend fun countFrom(owner: String, from: String): Int

    @Query("DELETE FROM tutorial_videos WHERE ownerPubkey = :owner AND fromPubkey = :from AND id = :id")
    suspend fun delete(owner: String, from: String, id: String): Int

    /**
     * Records the blob an own upload went out as, and only that. The upload
     * takes minutes, and the rider may edit the row meanwhile; writing the whole
     * row back would put the old title over the new one. [server] is the one
     * it was uploaded to. Returns 0 when the row is gone, which tells the
     * caller the blob it just put up has no owner.
     */
    @Query(
        "UPDATE tutorial_videos SET blobHash = :hash, blobUrl = :url, blobServer = :server, contentKey = :key " +
            "WHERE ownerPubkey = :owner AND fromPubkey = '' AND id = :id",
    )
    suspend fun setBlob(owner: String, id: String, hash: String, url: String, server: String, key: String): Int

    /**
     * Forgets the blob [hash] after it was deleted from Blossom, touching
     * nothing else, and only while the row still names that very blob: a
     * compare-and-clear, so it holds whatever `shared` says by now, and a
     * newer blob recorded since is left alone.
     */
    @Query(
        "UPDATE tutorial_videos SET blobHash = NULL, blobUrl = NULL, blobServer = NULL, contentKey = NULL " +
            "WHERE ownerPubkey = :owner AND fromPubkey = '' AND id = :id AND blobHash = :hash",
    )
    suspend fun clearBlob(owner: String, id: String, hash: String): Int

    /** Marks (or, with null, unmarks) a received tutorial "it worked for me". */
    @Query("UPDATE tutorial_videos SET workedAt = :at WHERE ownerPubkey = :owner AND fromPubkey = :from AND id = :id")
    suspend fun setWorkedAt(owner: String, from: String, id: String, at: Long?): Int

    // ---- tombstones: a friend withdrew this `d` at this time -----------------

    @Query("SELECT * FROM tutorial_video_tombstones WHERE ownerPubkey = :owner AND fromPubkey = :from AND id = :id")
    suspend fun tombstone(owner: String, from: String, id: String): TutorialVideoTombstoneEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putTombstone(row: TutorialVideoTombstoneEntity)

    @Query("DELETE FROM tutorial_video_tombstones WHERE ownerPubkey = :owner AND fromPubkey = :from AND id = :id")
    suspend fun deleteTombstone(owner: String, from: String, id: String): Int

    /** Forgets the tombstones this phone recorded before [before] (seconds), for every sender of [owner]. */
    @Query("DELETE FROM tutorial_video_tombstones WHERE ownerPubkey = :owner AND recordedAt < :before")
    suspend fun pruneTombstones(owner: String, before: Long): Int

    /** Keeps only the [keep] most recently recorded tombstones of one sender. */
    @Query(
        "DELETE FROM tutorial_video_tombstones WHERE ownerPubkey = :owner AND fromPubkey = :from AND id NOT IN (" +
            "SELECT id FROM tutorial_video_tombstones WHERE ownerPubkey = :owner AND fromPubkey = :from " +
            "ORDER BY recordedAt DESC, id LIMIT :keep)",
    )
    suspend fun trimTombstones(owner: String, from: String, keep: Int): Int

    // ---- marks: friends who said it worked for them, on the rider's own tutorial ----

    @Query("SELECT * FROM tutorial_marks WHERE ownerPubkey = :owner AND tutorialId = :tutorialId AND fromPubkey = :from")
    suspend fun mark(owner: String, tutorialId: String, from: String): TutorialMarkEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putMark(row: TutorialMarkEntity)

    /** The marks standing on one of the rider's own tutorials, oldest first: a taken-back one is not among them. */
    @Query(
        "SELECT * FROM tutorial_marks WHERE ownerPubkey = :owner AND tutorialId = :tutorialId AND withdrawn = 0 " +
            "ORDER BY at, fromPubkey",
    )
    fun observeMarks(owner: String, tutorialId: String): Flow<List<TutorialMarkEntity>>

    /** A deleted tutorial takes its marks with it. */
    @Query("DELETE FROM tutorial_marks WHERE ownerPubkey = :owner AND tutorialId = :tutorialId")
    suspend fun deleteMarksFor(owner: String, tutorialId: String): Int

    /**
     * The rider's own uploads, for the export: received rows are other riders'
     * words and are left out of the backup, here in the query rather than
     * further along where somebody could forget.
     */
    @Query("SELECT * FROM tutorial_videos WHERE fromPubkey = ''")
    suspend fun all(): List<TutorialVideoEntity>
}

@Dao
interface SpotPhotoDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(photo: SpotPhotoEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(photos: List<SpotPhotoEntity>)

    @Query("SELECT * FROM spot_photos WHERE spotId = :spotId ORDER BY addedAt")
    fun observeForSpot(spotId: String): Flow<List<SpotPhotoEntity>>

    @Query("SELECT * FROM spot_photos WHERE spotId = :spotId ORDER BY addedAt")
    suspend fun forSpot(spotId: String): List<SpotPhotoEntity>
}

/**
 * Calendar events (decisions-v0.2 §13).
 *
 * Every "what is on" query is a window on `startsAt`, which is the sort key
 * the class comment on [EventEntity] explains: SQLite puts the list in order
 * and narrows it to roughly the right range, and `EventTimes` decides in the
 * reader's own zone what is actually still upcoming. The slack in the range is
 * a day either way, which is cheap and is the only way a date-based event and
 * a time-based one can be ordered against each other at all.
 */
@Dao
interface EventDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(event: EventEntity)

    @Query("SELECT * FROM events ORDER BY startsAt")
    fun observeAll(): Flow<List<EventEntity>>

    /**
     * Everything that has not obviously finished, oldest first.
     *
     * [since] is a day before the caller's "now" on purpose: a date-based
     * event's key is midnight UTC, and a reader in New Zealand asking at
     * 10 a.m. on the 12th would otherwise never see the 12th's jam.
     */
    @Query("SELECT * FROM events WHERE COALESCE(endsAt, startsAt) >= :since ORDER BY startsAt LIMIT :limit")
    fun observeFrom(since: Long, limit: Int = 400): Flow<List<EventEntity>>

    @Query("SELECT * FROM events WHERE spotId = :spotId ORDER BY startsAt")
    fun observeAtSpot(spotId: String): Flow<List<EventEntity>>

    /** Events in a region, by the geohash prefix the subscription already asks for. */
    @Query("SELECT * FROM events WHERE geohash LIKE :prefix || '%' ORDER BY startsAt LIMIT :limit")
    fun observeNear(prefix: String, limit: Int = 200): Flow<List<EventEntity>>

    @Query("SELECT * FROM events WHERE address = :address")
    fun observeOne(address: String): Flow<EventEntity?>

    @Query("SELECT * FROM events WHERE address = :address")
    suspend fun byAddress(address: String): EventEntity?

    /** The addresses worth asking a relay for RSVPs about, newest events first. */
    @Query("SELECT address FROM events ORDER BY startsAt DESC LIMIT :limit")
    suspend fun addresses(limit: Int): List<String>

    /** The rider's own events, for the deletion request that withdraws one. */
    @Query("SELECT * FROM events WHERE authorPubkey = :pubkey ORDER BY startsAt DESC")
    suspend fun byAuthor(pubkey: String): List<EventEntity>

    /**
     * Everything a set of pubkeys has announced, for §17's "Events by this
     * brand": a brand's own events are the events its **verified owner**
     * published, because a brand is a key here and nothing else.
     */
    @Query("SELECT * FROM events WHERE authorPubkey IN (:pubkeys) ORDER BY startsAt")
    fun observeByAuthors(pubkeys: List<String>): Flow<List<EventEntity>>

    @Query("DELETE FROM events WHERE address = :address")
    suspend fun delete(address: String)
}

@Dao
interface RsvpDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rsvp: RsvpEntity)

    @Query("SELECT * FROM rsvps WHERE eventAddress = :address ORDER BY createdAt")
    fun observeForEvent(address: String): Flow<List<RsvpEntity>>

    /** Every answer this device holds, so a list row can show its own head count. */
    @Query("SELECT * FROM rsvps")
    fun observeAll(): Flow<List<RsvpEntity>>

    @Query("SELECT * FROM rsvps WHERE eventAddress = :address AND authorPubkey = :pubkey")
    fun observeMine(address: String, pubkey: String): Flow<RsvpEntity?>

    @Query("SELECT * FROM rsvps WHERE eventAddress = :address AND authorPubkey = :pubkey")
    suspend fun mine(address: String, pubkey: String): RsvpEntity?

    @Query("DELETE FROM rsvps WHERE eventAddress = :address")
    suspend fun deleteForEvent(address: String)

    @Query("DELETE FROM rsvps WHERE eventAddress = :address AND authorPubkey = :pubkey")
    suspend fun delete(address: String, pubkey: String)
}

/** The supporter badge cache (decisions-v0.2 §13a). */
@Dao
interface SupporterDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(supporter: SupporterEntity)

    @Query("SELECT * FROM supporters")
    fun observeAll(): Flow<List<SupporterEntity>>

    @Query("SELECT * FROM supporters WHERE pubkey = :pubkey")
    fun observeOne(pubkey: String): Flow<SupporterEntity?>

    @Query("SELECT * FROM supporters WHERE pubkey = :pubkey")
    suspend fun byPubkey(pubkey: String): SupporterEntity?
}

@Dao
interface ClaimDao {
    /**
     * A claim being written for the first time.
     *
     * Every caller is an insert of a claim that has just been made or has just
     * come out of a backup; an edit goes through [updateTags], which is the
     * only write here that is allowed to touch a row that already exists.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(claim: ClaimEntity)

    /**
     * What the tag step and the share sheet own, and nothing else.
     *
     * The whole point is the columns this does *not* name. A claim row holds
     * where it was published -- the signed event, the blob and its key, the
     * NIP-71 video's id and kind -- and the domain
     * [dev.forgesworn.skative.core.Claim] does not carry any of it, so writing
     * the row back from the domain type wrote nulls over all of it. The rider
     * saw that as an unpublish that could not withdraw the video every other
     * client can see, and a re-share that uploaded the clip a second time.
     *
     * The tier is absent for the same reason: it is the publisher's column,
     * written when a job actually goes out ([ClaimPublicationDao]), and a tag
     * edit holding a stale copy of the claim must not put it back.
     */
    @Query(
        """
        UPDATE claims SET
            trickId = :trickId,
            contextId = :contextId,
            modifierIds = :modifierIds,
            variantKey = :variantKey,
            label = :label,
            outcome = :outcome,
            caption = :caption,
            spotId = :spotId,
            filmedByPubkey = :filmedByPubkey,
            showSpotPublicly = :showSpotPublicly,
            notForU18 = :notForU18,
            postToNostrFeed = :postToNostrFeed,
            brandIds = :brandIds
        WHERE id = :id
        """,
    )
    suspend fun updateTags(
        id: String,
        trickId: String,
        contextId: String,
        modifierIds: String,
        variantKey: String,
        label: String,
        outcome: String,
        caption: String?,
        spotId: String?,
        filmedByPubkey: String?,
        showSpotPublicly: Boolean,
        notForU18: Boolean,
        brandIds: String,
        postToNostrFeed: Boolean = false,
    )

    /**
     * Where the clip was, and nothing else (§20c).
     *
     * Separate from [updateTags] because it is a different edit: the spot is
     * outside the vouch content hash, so moving a clip to the right park is
     * not the kind of change that unpicks what a witness said, and the write
     * must not carry a stale copy of the trick alongside it.
     */
    @Query("UPDATE claims SET spotId = :spotId WHERE id = :id")
    suspend fun updateSpot(id: String, spotId: String?)

    @Transaction
    @Query("SELECT * FROM claims WHERE sport = :sport ORDER BY performedAt DESC")
    fun observeBySport(sport: String): Flow<List<ClaimWithMedia>>

    /** Across every sport, for the [dev.forgesworn.skative.ui.timeline.TimelineScreen] and search. */
    @Transaction
    @Query("SELECT * FROM claims ORDER BY performedAt DESC")
    fun observeAll(): Flow<List<ClaimWithMedia>>

    @Transaction
    @Query("SELECT * FROM claims WHERE variantKey = :variantKey ORDER BY performedAt DESC")
    fun observeByVariant(variantKey: String): Flow<List<ClaimWithMedia>>

    /** How many landed claims the rider has of exactly this variant (a [dev.forgesworn.skative.data.db.storageKey]). */
    @Query("SELECT COUNT(*) FROM claims WHERE variantKey = :variantKey AND outcome = 'LANDED'")
    suspend fun landedCount(variantKey: String): Int

    @Transaction
    @Query("SELECT * FROM claims WHERE id = :id")
    fun observeById(id: String): Flow<ClaimWithMedia?>

    @Transaction
    @Query("SELECT * FROM claims WHERE id = :id")
    suspend fun byId(id: String): ClaimWithMedia?

    @Transaction
    @Query("SELECT * FROM claims WHERE spotId = :spotId ORDER BY performedAt DESC")
    fun observeBySpot(spotId: String): Flow<List<ClaimWithMedia>>

    @Query("SELECT * FROM claims WHERE clipId = :clipId")
    suspend fun forClip(clipId: String): List<ClaimEntity>

    /** Every claim in a session, for the one-off migration of free-text spot names. */
    @Query("SELECT * FROM claims WHERE sessionId = :sessionId")
    suspend fun forSession(sessionId: String): List<ClaimEntity>

    @Query("UPDATE claims SET spotId = :spotId WHERE id = :id")
    suspend fun setSpotId(id: String, spotId: String)

    /**
     * Moves one claim into another session (decisions-v0.2 §3's editable
     * sessions).
     *
     * A targeted UPDATE and not an upsert: REPLACE on a claim row deletes it
     * first, taking its publication row and its vouches with it, and none of
     * that has anything to do with which evening the clip belongs to.
     */
    @Query("UPDATE claims SET sessionId = :sessionId WHERE id = :id")
    suspend fun setSessionId(id: String, sessionId: String)

    /**
     * Lets go of a line: its tricks stay claims, and stop saying they are part
     * of one (decisions-v0.2 §25o). A targeted UPDATE, for [setSessionId]'s reason.
     */
    @Query("UPDATE claims SET lineId = NULL WHERE lineId = :lineId")
    suspend fun clearLine(lineId: String)

    @Query("SELECT COUNT(*) FROM claims WHERE sessionId = :sessionId")
    suspend fun countInSession(sessionId: String): Int

    @Query("DELETE FROM claims WHERE id = :id")
    suspend fun delete(id: String)

    /** Every claim, for [dev.forgesworn.skative.data.export.ScrapbookExporter]. */
    @Query("SELECT * FROM claims")
    suspend fun all(): List<ClaimEntity>
}

/**
 * A "working on it" marker for a base trick (decisions-v0.2 §3), independent
 * of any clip. Backs the trick detail screen's toggle and the bag's
 * "Working on" section.
 */
@Dao
interface TrickGoalDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(goal: TrickGoalEntity)

    @Query("SELECT * FROM trick_goals WHERE sport = :sport ORDER BY createdAt DESC")
    fun observeBySport(sport: String): Flow<List<TrickGoalEntity>>

    @Query("SELECT * FROM trick_goals WHERE sport = :sport AND trickId = :trickId AND contextId = :contextId LIMIT 1")
    suspend fun find(sport: String, trickId: String, contextId: String): TrickGoalEntity?

    @Query("DELETE FROM trick_goals WHERE id = :id")
    suspend fun delete(id: String)

    /** Every goal, for [dev.forgesworn.skative.data.export.ScrapbookExporter]. */
    @Query("SELECT * FROM trick_goals")
    suspend fun all(): List<TrickGoalEntity>
}

// ---- Phase 3 -----------------------------------------------------------------

/**
 * The friend list. Every query but [anyByPubkey] hides removed friends: the row
 * survives a removal so the shared secret and the content keys that go with it
 * do too, but a removed friend is not a friend.
 */
@Dao
interface FriendDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(friend: FriendEntity)

    @Query("SELECT * FROM friends WHERE removedAt IS NULL ORDER BY COALESCE(localName, name, pubkey)")
    fun observeAll(): Flow<List<FriendEntity>>

    @Query("SELECT * FROM friends WHERE removedAt IS NULL ORDER BY COALESCE(localName, name, pubkey)")
    suspend fun all(): List<FriendEntity>

    @Query("SELECT * FROM friends WHERE pubkey = :pubkey AND removedAt IS NULL")
    fun observeOne(pubkey: String): Flow<FriendEntity?>

    @Query("SELECT * FROM friends WHERE pubkey = :pubkey AND removedAt IS NULL")
    suspend fun byPubkey(pubkey: String): FriendEntity?

    /** Including one who has been removed, so re-adding them restores what they had. */
    @Query("SELECT * FROM friends WHERE pubkey = :pubkey")
    suspend fun anyByPubkey(pubkey: String): FriendEntity?

    /**
     * Everyone, tombstones included, for
     * [dev.forgesworn.skative.data.export.ScrapbookExporter].
     *
     * The one query here that does not hide a removed friend, and deliberately:
     * their row carries the shared secret and stands behind the content keys
     * for every clip they ever sent, so a backup that dropped it would make a
     * restore the moment a falling-out became permanent.
     */
    @Query("SELECT * FROM friends")
    suspend fun allIncludingRemoved(): List<FriendEntity>

    @Query("UPDATE friends SET removedAt = :at WHERE pubkey = :pubkey")
    suspend fun markRemoved(pubkey: String, at: Long)

    @Query("DELETE FROM friends WHERE pubkey = :pubkey")
    suspend fun delete(pubkey: String)
}

@Dao
interface RemoteClaimDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(claim: RemoteClaimEntity)

    /**
     * The claims a brand is tagged on (§17's "Clips tagged").
     *
     * The comma-joined column is matched with its separators put back --
     * `,a,b,` LIKE `%,a,%` -- so `brand:isle` never matches
     * `brand:isle-supply`. A prefix match would put one brand's clips on
     * another brand's page, which is exactly the failure §17's ids exist to
     * avoid.
     */
    @Query(
        """
        SELECT * FROM remote_claims
        WHERE ',' || brandIds || ',' LIKE '%,' || :brandId || ',%'
        ORDER BY createdAt DESC LIMIT :limit
        """,
    )
    fun observeTaggedWithBrand(brandId: String, limit: Int = 60): Flow<List<RemoteClaimEntity>>

    /** Explicit, account-scoped My Signet allow-list. */
    @Query(
        """
        SELECT * FROM remote_claims
        WHERE ',' || brandIds || ',' LIKE '%,' || :brandId || ',%'
        AND (authorPubkey = :me OR authorPubkey IN (:friendPubkeys))
        ORDER BY createdAt DESC LIMIT :limit
        """,
    )
    fun observeTaggedWithBrandForContacts(friendPubkeys: List<String>, me: String, brandId: String, limit: Int = 60): Flow<List<RemoteClaimEntity>>

    /**
     * The rider and their friends, among the authors whose clips this device
     * holds, newest first.
     *
     * §17's sponsorship subscription asks about them: a feed row that says
     * "rides for X" needs the proof to have been fetched, and the only people
     * worth asking about are the ones whose names are actually on screen.
     *
     * An allow-list, and it has to be. Since §14 a stranger's claim reaches
     * this table the moment a rider opens a clip from the open feed -- and the
     * pubkeys this returns go into a relay filter on the next launch, which
     * would tell every relay the rider connects to exactly whose clip they
     * once tapped.
     *
     * `GROUP BY` rather than `SELECT DISTINCT`, because the ordering is on a
     * column that is not in the result: one row per author, ordered by their
     * most recent clip.
     */
    @Query(
        """
        SELECT authorPubkey FROM remote_claims
        WHERE authorPubkey = :me
           OR authorPubkey IN (SELECT pubkey FROM friends WHERE removedAt IS NULL)
        GROUP BY authorPubkey
        ORDER BY MAX(createdAt) DESC
        LIMIT :limit
        """,
    )
    suspend fun feedAuthors(me: String, limit: Int): List<String>

    /** Explicit, account-scoped My Signet allow-list. */
    @Query(
        """
        SELECT authorPubkey FROM remote_claims
        WHERE authorPubkey = :me
           OR authorPubkey IN (:friendPubkeys)
        GROUP BY authorPubkey
        ORDER BY MAX(createdAt) DESC
        LIMIT :limit
        """,
    )
    suspend fun feedAuthorsForContacts(friendPubkeys: List<String>, me: String, limit: Int): List<String>

    /**
     * Forgets the claims of people the rider has no relationship with at all.
     *
     * Since §14 a stranger's kind 30580 can reach this table: opening a clip
     * from the Everyone feed fetches the claim behind it so the rider can read
     * and vouch for it. Those rows are a cache of the open feed and go when it
     * does -- otherwise turning the feed off leaves the strangers behind, and
     * every one of them is a pubkey this device goes on naming in relay
     * filters on the next launch.
     *
     * Anyone with a `friends` row survives, **including a removed one**. The
     * tombstone is there for a reason ([FriendEntity.removedAt]): these rows
     * hold the content keys for the Friends clips that person sent, each of
     * which arrived exactly once, and a falling-out mended a week later must
     * not have cost the rider the clips.
     */
    @Query(
        """
        DELETE FROM remote_claims
        WHERE authorPubkey != :me
          AND authorPubkey NOT IN (SELECT pubkey FROM friends)
        """,
    )
    suspend fun deleteStrangers(me: String)

    @Query("DELETE FROM remote_claims WHERE authorPubkey != :me AND contentKeyHex IS NULL AND authorPubkey NOT IN (:friendPubkeys) AND authorPubkey NOT IN (SELECT pubkey FROM friends)")
    suspend fun deleteStrangersForContacts(me: String, friendPubkeys: List<String>)


    /**
     * The Friends feed: the rider's friends, not the rider.
     *
     * A removed friend's claims are hidden, not deleted -- the row carries the
     * content key for their clip, and it only ever arrives once.
     *
     * Stated as an allow-list rather than as "everyone except removed
     * friends", which is what it used to be. Since §14 a stranger's kind 30580
     * can reach this table (the Everyone feed fetches one when a rider opens a
     * claim from the open feed), and the Friends feed is explicitly unaffected
     * by that switch. An allow-list cannot leak; a deny-list has to be
     * remembered every time a new door is opened.
     *
     * No longer admits the rider's own pubkey (§33/§35): the feed answers
     * "what have other riders done?", and the rider's own clips already live
     * in the Bag, the Timeline and their sessions, so seeing them a second
     * time here would only push a friend who rides less off the screen.
     */
    @Query(
        """
        SELECT * FROM remote_claims
        WHERE authorPubkey IN (SELECT pubkey FROM friends WHERE removedAt IS NULL)
        ORDER BY createdAt DESC LIMIT :limit
        """,
    )
    fun observeFeed(limit: Int = 200): Flow<List<RemoteClaimEntity>>

    /** Explicit, account-scoped My Signet allow-list. */
    @Query(
        """
        SELECT * FROM remote_claims
        WHERE authorPubkey IN (:friendPubkeys)
        ORDER BY createdAt DESC LIMIT :limit
        """,
    )
    fun observeFeedForContacts(friendPubkeys: List<String>, limit: Int = 200): Flow<List<RemoteClaimEntity>>

    /**
     * One author's clips, for their profile page.
     *
     * An allow-list, for [observeFeed]'s reason and no other: the author has
     * to be the rider or a friend of theirs. Stated as "everyone except a
     * removed friend", which is what it used to be, it admitted every stranger
     * whose claim the Everyone feed had cached (§14).
     */
    @Query(
        """
        SELECT * FROM remote_claims
        WHERE authorPubkey = :pubkey
          AND (
              authorPubkey = :me
              OR authorPubkey IN (SELECT pubkey FROM friends WHERE removedAt IS NULL)
          )
        ORDER BY createdAt DESC
        """,
    )
    fun observeByAuthor(pubkey: String, me: String): Flow<List<RemoteClaimEntity>>

    /** Explicit, account-scoped My Signet allow-list. */
    @Query(
        """
        SELECT * FROM remote_claims
        WHERE authorPubkey = :pubkey
          AND (
              authorPubkey = :me
              OR authorPubkey IN (:friendPubkeys)
          )
        ORDER BY createdAt DESC
        """,
    )
    fun observeByAuthorForContacts(friendPubkeys: List<String>, pubkey: String, me: String): Flow<List<RemoteClaimEntity>>

    @Query("SELECT * FROM remote_claims WHERE authorPubkey = :pubkey ORDER BY createdAt DESC")
    suspend fun byAuthor(pubkey: String): List<RemoteClaimEntity>

    /**
     * A friend's clips from around here.
     *
     * A prefix match on the precision-5 geohash, because that is the most a
     * claim ever carries (decisions-v0.2 §4): this answers "near this spot",
     * never "at this spot", and the screen says so.
     *
     * The author test is [observeFeed]'s allow-list, and it has to be: the
     * spot screen renders this under the friends' heading, and §14 is explicit
     * that the friends surfaces are unaffected by the open feed switch. A
     * stranger's claim reaches this table the moment the rider opens a clip
     * from the Everyone feed, and a deny-list would put it at their local park
     * as a friend's.
     */
    @Query(
        """
        SELECT * FROM remote_claims
        WHERE geohash LIKE :prefix || '%'
          AND (
              authorPubkey = :me
              OR authorPubkey IN (SELECT pubkey FROM friends WHERE removedAt IS NULL)
          )
        ORDER BY createdAt DESC LIMIT :limit
        """,
    )
    fun observeNear(prefix: String, me: String, limit: Int = 50): Flow<List<RemoteClaimEntity>>

    /** Explicit, account-scoped My Signet allow-list. */
    @Query(
        """
        SELECT * FROM remote_claims
        WHERE geohash LIKE :prefix || '%'
          AND (
              authorPubkey = :me
              OR authorPubkey IN (:friendPubkeys)
          )
        ORDER BY createdAt DESC LIMIT :limit
        """,
    )
    fun observeNearForContacts(friendPubkeys: List<String>, prefix: String, me: String, limit: Int = 50): Flow<List<RemoteClaimEntity>>

    /**
     * A friend's clips claimed exactly at this spot: a Friends claim, or a
     * Public claim its author opted in on, carries the spot id (see
     * [dev.forgesworn.skative.social.ClaimMapping]). Precise where
     * [observeNear] is only ever "nearby".
     */
    @Query(
        """
        SELECT * FROM remote_claims
        WHERE spotId = :spotId
          AND (
              authorPubkey = :me
              OR authorPubkey IN (SELECT pubkey FROM friends WHERE removedAt IS NULL)
          )
        ORDER BY createdAt DESC LIMIT :limit
        """,
    )
    fun observeAtSpot(spotId: String, me: String, limit: Int = 50): Flow<List<RemoteClaimEntity>>

    /** Explicit, account-scoped My Signet allow-list. */
    @Query(
        """
        SELECT * FROM remote_claims
        WHERE spotId = :spotId
          AND (
              authorPubkey = :me
              OR authorPubkey IN (:friendPubkeys)
          )
        ORDER BY createdAt DESC LIMIT :limit
        """,
    )
    fun observeAtSpotForContacts(friendPubkeys: List<String>, spotId: String, me: String, limit: Int = 50): Flow<List<RemoteClaimEntity>>

    @Query("SELECT * FROM remote_claims WHERE address = :address")
    fun observeOne(address: String): Flow<RemoteClaimEntity?>

    @Query("SELECT * FROM remote_claims WHERE address = :address")
    suspend fun byAddress(address: String): RemoteClaimEntity?

    /**
     * Every mirrored claim, for
     * [dev.forgesworn.skative.data.export.ScrapbookExporter]: the rows hold the
     * content keys for friends' clips, and those arrive once.
     */
    @Query("SELECT * FROM remote_claims")
    suspend fun all(): List<RemoteClaimEntity>

    @Query("DELETE FROM remote_claims WHERE authorPubkey = :pubkey")
    suspend fun deleteByAuthor(pubkey: String)

    /** Deleting a game outright (§40): the opponent's cached move videos it named. */
    @Query("DELETE FROM remote_claims WHERE address IN (:addresses)")
    suspend fun deleteByAddresses(addresses: List<String>)
}

/** Friends' trains, delivered at the Friends tier (§15). */
@Dao
interface RemoteTrainDao {
    @Query("DELETE FROM remote_trains WHERE id = :id")
    suspend fun delete(id: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(train: RemoteTrainEntity)

    @Query("SELECT * FROM remote_trains WHERE id = :id")
    suspend fun byId(id: String): RemoteTrainEntity?

    @Query("SELECT * FROM remote_trains WHERE id = :id")
    fun observeOne(id: String): Flow<RemoteTrainEntity?>

    /**
     * The trains the Friends feed shows: [RemoteClaimDao.observeFeed]'s
     * allow-list, word for word. A current friend's, never the rider's own
     * (§33) -- the filmer's wrap to themselves is there so a second device can
     * recover the key, not so the run appears twice.
     */
    @Query(
        """
        SELECT * FROM remote_trains
        WHERE authorPubkey IN (SELECT pubkey FROM friends WHERE removedAt IS NULL)
        ORDER BY createdAt DESC LIMIT :limit
        """,
    )
    fun observeFeed(limit: Int = 200): Flow<List<RemoteTrainEntity>>

    /** Explicit, account-scoped My Signet allow-list. */
    @Query(
        """
        SELECT * FROM remote_trains
        WHERE authorPubkey IN (:friendPubkeys)
        ORDER BY createdAt DESC LIMIT :limit
        """,
    )
    fun observeFeedForContacts(friendPubkeys: List<String>, limit: Int = 200): Flow<List<RemoteTrainEntity>>

    /**
     * A friend's trains a brand is tagged on (§17's "Clips tagged"): the
     * filmer tagged the boards under the run once, for the train.
     *
     * [RemoteClaimDao.observeTaggedWithBrand]'s separator-bounded match, with
     * [observeFeed]'s allow-list -- nothing but friends ever reaches this
     * table, and a removed friend's run should not stay on a brand page.
     */
    @Query(
        """
        SELECT * FROM remote_trains
        WHERE ',' || brandIds || ',' LIKE '%,' || :brandId || ',%'
          AND authorPubkey IN (SELECT pubkey FROM friends WHERE removedAt IS NULL)
        ORDER BY createdAt DESC LIMIT :limit
        """,
    )
    fun observeTaggedWithBrand(brandId: String, limit: Int = 60): Flow<List<RemoteTrainEntity>>

    /** Explicit, account-scoped My Signet allow-list. */
    @Query(
        """
        SELECT * FROM remote_trains
        WHERE ',' || brandIds || ',' LIKE '%,' || :brandId || ',%'
          AND authorPubkey IN (:friendPubkeys)
        ORDER BY createdAt DESC LIMIT :limit
        """,
    )
    fun observeTaggedWithBrandForContacts(friendPubkeys: List<String>, brandId: String, limit: Int = 60): Flow<List<RemoteTrainEntity>>

    /**
     * For the export (§35 session 4, item 7a).
     *
     * A friend's train key arrives once, inside the gift wrap that carried
     * it, and is never sent again -- so a restore without this row is a
     * restore that cannot open a single one of their trains, ever, the same
     * reason `remote_claims` is in the zip.
     */
    @Query("SELECT * FROM remote_trains")
    suspend fun all(): List<RemoteTrainEntity>
}

@Dao
interface VouchDao {
    @Query("DELETE FROM vouches WHERE claimAddress = :address")
    suspend fun deleteForClaim(address: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(vouch: VouchEntity)

    @Query("SELECT * FROM vouches WHERE claimAddress = :address ORDER BY createdAt DESC")
    fun observeForClaim(address: String): Flow<List<VouchEntity>>

    @Query("SELECT * FROM vouches WHERE claimAddress = :address ORDER BY createdAt DESC")
    suspend fun forClaim(address: String): List<VouchEntity>

    @Query("SELECT * FROM vouches WHERE voucherPubkey = :pubkey AND claimAddress = :address LIMIT 1")
    suspend fun mine(address: String, pubkey: String): VouchEntity?

    /** Every row one voucher holds for one claim: one, once [replaceFor] has had its way. */
    @Query("SELECT * FROM vouches WHERE claimAddress = :address AND voucherPubkey = :voucher COLLATE NOCASE")
    suspend fun byVoucher(address: String, voucher: String): List<VouchEntity>

    @Query("DELETE FROM vouches WHERE claimAddress = :address AND voucherPubkey = :voucher COLLATE NOCASE")
    suspend fun deleteByVoucher(address: String, voucher: String)

    /**
     * Writes [row] as its voucher's one vouch for its claim (review M12).
     *
     * Rows were keyed by event id alone, so every re-vouch, every `d` the
     * voucher cared to invent and every re-spelling of an id was one more
     * row -- and one more in the count. NIP-VA's addressable slot is one per
     * voucher per claim, and so is this table now.
     */
    @Transaction
    suspend fun replaceFor(row: VouchEntity) {
        deleteByVoucher(row.claimAddress, row.voucherPubkey)
        upsert(row)
    }

    /** Every vouch, for [dev.forgesworn.skative.data.export.ScrapbookExporter]. */
    @Query("SELECT * FROM vouches")
    suspend fun all(): List<VouchEntity>

    /**
     * Every vouch, observed, for the player's overlay (§20b).
     *
     * The overlay names a vouch count on every page of a deck, and a deck is a
     * whole session or a whole sport: one flow over a table that holds tens of
     * rows beats one query per page, and it keeps the count live while the
     * rider is watching.
     */
    @Query("SELECT * FROM vouches")
    fun observeAll(): Flow<List<VouchEntity>>

    /**
     * One claim's vouches as the retention rule reads them (§14).
     *
     * Id, `created_at` and signer, which is everything
     * [dev.forgesworn.skative.social.FeedRetention.overflowingVouches] needs to
     * decide -- and a claim's vouches are a handful of rows, bounded by that
     * very function, so reading them all on a write is a page and not a table.
     */
    @Query("SELECT id, createdAt, voucherPubkey FROM vouches WHERE claimAddress = :address")
    suspend fun stamps(address: String): List<dev.forgesworn.skative.social.FeedRetention.VouchStamp>

    @Query("DELETE FROM vouches WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)


    /**
     * Other riders' vouches on [claimant]'s claims, newest first and bounded,
     * for the inbox check (§25d) that tells the rider about new ones.
     */
    @Query(
        """
        SELECT * FROM vouches
        WHERE claimantPubkey = :claimant COLLATE NOCASE AND voucherPubkey != :claimant COLLATE NOCASE
        ORDER BY createdAt DESC
        LIMIT :limit
        """,
    )
    suspend fun onClaimsOf(claimant: String, limit: Int): List<VouchEntity>
}

@Dao
interface OutboxDao {
    /**
     * Updates in place, never delete-and-insert.
     *
     * `INSERT OR REPLACE` gave the row a new `rowid` on every save, and
     * `rowid` is what orders two jobs queued in one millisecond ([runnable]).
     * A withdrawal saved RUNNING and sent back to wait for My Signet came out
     * behind the republish queued with it, which it would then delete.
     */
    @Upsert
    suspend fun upsert(job: OutboxEntity)

    /** PENDING or RUNNING to RUNNING, and nothing at all for a row that is gone or settled. */
    @Query("UPDATE outbox SET state = 'RUNNING', updatedAt = :at WHERE id = :id AND state IN ('PENDING', 'RUNNING')")
    suspend fun markRunning(id: String, at: Long): Int

    /** A running job's progress; nothing at all for a row that has been deleted. */
    @Query("UPDATE outbox SET progress = :progress, updatedAt = :at WHERE id = :id")
    suspend fun setProgress(id: String, progress: Int, at: Long)

    /**
     * What the processor works through, oldest first.
     *
     * `rowid` breaks the tie, and it has to: two jobs queued by one tap share
     * a millisecond, and for a claim moving Public to Friends their order is
     * the whole point -- the withdrawal of what the wider audience was given
     * has to run before the narrower publish that replaces it. `ORDER BY
     * createdAt` alone leaves that to SQLite.
     */
    @Query("SELECT * FROM outbox WHERE state IN ('PENDING', 'RUNNING') ORDER BY createdAt, rowid")
    suspend fun runnable(): List<OutboxEntity>

    /** [runnable], for the jobs one pubkey queued. The processor runs nothing else. */
    @Query(
        "SELECT * FROM outbox WHERE state IN ('PENDING', 'RUNNING') AND pubkey = :pubkey ORDER BY createdAt, rowid",
    )
    suspend fun runnableFor(pubkey: String): List<OutboxEntity>

    /** How many of [pubkey]'s jobs are waiting to go. */
    @Query("SELECT COUNT(*) FROM outbox WHERE state IN ('PENDING', 'RUNNING') AND pubkey = :pubkey")
    fun observeWaitingCount(pubkey: String): Flow<Int>

    @Query("SELECT * FROM outbox WHERE claimId = :claimId ORDER BY createdAt DESC")
    fun observeForClaim(claimId: String): Flow<List<OutboxEntity>>

    @Query("SELECT * FROM outbox ORDER BY createdAt DESC LIMIT :limit")
    fun observeAll(limit: Int = 50): Flow<List<OutboxEntity>>

    @Query("SELECT * FROM outbox WHERE id = :id")
    suspend fun byId(id: String): OutboxEntity?

    /**
     * Why [pubkey]'s waiting profile edit is waiting, if it has said
     * (`lastError` on the unfinished PUBLISH_PROFILE row). There is at most
     * one: a newer edit absorbs the older ones.
     */
    @Query(
        "SELECT lastError FROM outbox WHERE type = 'PUBLISH_PROFILE' AND pubkey = :pubkey " +
            "AND state IN ('PENDING', 'RUNNING') ORDER BY rowid DESC LIMIT 1",
    )
    fun observeProfileWaitReason(pubkey: String): Flow<String?>

    /**
     * [pubkey]'s jobs of one [type] in [states], in the order they were
     * queued: by `rowid`, which [upsert] keeps stable, and not by `createdAt`,
     * which is the wall clock and is rewritten when a job goes to the back.
     */
    @Query("SELECT * FROM outbox WHERE type = :type AND pubkey = :pubkey AND state IN (:states) ORDER BY rowid")
    suspend fun ofType(type: String, pubkey: String, states: List<String>): List<OutboxEntity>

    @Query("SELECT * FROM outbox WHERE claimId = :claimId")
    suspend fun forClaim(claimId: String): List<OutboxEntity>

    /** The FAILED jobs of one [type] queued at or after [since]. */
    @Query("SELECT * FROM outbox WHERE state = 'FAILED' AND type = :type AND createdAt >= :since ORDER BY rowid")
    suspend fun failedOfTypeSince(type: String, since: Long): List<OutboxEntity>

    @Query("DELETE FROM outbox WHERE id = :id")
    suspend fun delete(id: String)

    /** Everything queued for a claim that no longer exists. */
    @Query("DELETE FROM outbox WHERE claimId = :claimId")
    suspend fun deleteForClaim(claimId: String)

    /**
     * A deleted claim's queued work, **except its withdrawals** (review
     * 0.5.2, M11): an UNPUBLISH_CLAIM carries handles -- an older blob, a
     * retired video -- that may be the only copy left once the row is gone.
     */
    @Query("DELETE FROM outbox WHERE claimId = :claimId AND type != 'UNPUBLISH_CLAIM'")
    suspend fun deleteAllButWithdrawalsForClaim(claimId: String)

    /**
     * A deleted claim's withdrawals that ran out of attempts, back in the
     * queue: deleting the claim is the rider asking again, and nothing will
     * show a Retry for a claim that is gone.
     */
    @Query(
        "UPDATE outbox SET state = 'PENDING', attempts = 0, signerTimeouts = 0, updatedAt = :at " +
            "WHERE claimId = :claimId AND type = 'UNPUBLISH_CLAIM' AND state = 'FAILED'",
    )
    suspend fun reviveWithdrawalsForClaim(claimId: String, at: Long)

    @Query("DELETE FROM outbox WHERE state = 'DONE'")
    suspend fun purgeDone()

    /**
     * Drops finished jobs, keeping the newest [keepNewest] of them.
     *
     * The table is a log as much as a queue: the clip screen reads it to say
     * what happened to a publish, and a rider who has just uploaded wants to
     * see that it went. So a handful stay. What must not stay is every job the
     * phone has ever run -- a year of them, each carrying its payload, on a
     * device whose whole scrapbook may be smaller.
     */
    @Query(
        """
        DELETE FROM outbox
        WHERE state = 'DONE'
          AND id NOT IN (
              SELECT id FROM outbox WHERE state = 'DONE' ORDER BY updatedAt DESC, rowid DESC LIMIT :keepNewest
          )
        """,
    )
    suspend fun purgeDone(keepNewest: Int)

    /**
     * The mute writes this device has queued and not yet flushed, oldest
     * first.
     *
     * Read by [dev.forgesworn.skative.social.MuteRepository] so a background
     * refresh does not hand a rider back somebody they blocked while the
     * queued PUBLISH_MUTE was still waiting for signal.
     */
    @Query("SELECT payload FROM outbox WHERE type = 'PUBLISH_MUTE' AND state IN ('PENDING', 'RUNNING') ORDER BY createdAt")
    suspend fun pendingMutePayloads(): List<String>
}

/** The publication columns of a claim, without dragging the whole row along. */
data class ClaimPublication(
    val id: String,
    val visibility: String,
    val publishedAt: Long?,
    val nostrEventJson: String?,
    val nostrEventId: String?,
    val blobSha256: String?,
    val blobUrl: String?,
    val stickerUrl: String?,
    val contentKeyHex: String? = null,
    val publishedClipSha256: String? = null,
    /** The NIP-71 video published beside a Public claim (§14), and its kind. */
    val videoEventId: String? = null,
    val noteEventId: String? = null,
    val videoKind: Int? = null,
    /** Where [blobUrl] and [stickerUrl] were uploaded (review 0.5.2, M8); null on older rows. */
    val blobServer: String? = null,
    val stickerServer: String? = null,
    /** The signed video and note, kept until a relay acknowledges them (review 0.5.2, M7). */
    val videoEventJson: String? = null,
    val noteEventJson: String? = null,
    /** Who a Friends share went to, comma-joined (review 0.5.2, M9); null on rows shared before. */
    val sharedWith: String? = null,
)

@Dao
interface ClaimPublicationDao {
    @Query(
        """
        SELECT id, visibility, publishedAt, nostrEventJson, nostrEventId, blobSha256, blobUrl, stickerUrl,
               contentKeyHex, publishedClipSha256, videoEventId, videoKind, noteEventId,
               blobServer, stickerServer, videoEventJson, noteEventJson, sharedWith
        FROM claims WHERE id = :id
        """,
    )
    fun observe(id: String): Flow<ClaimPublication?>

    @Query(
        """
        SELECT id, visibility, publishedAt, nostrEventJson, nostrEventId, blobSha256, blobUrl, stickerUrl,
               contentKeyHex, publishedClipSha256, videoEventId, videoKind, noteEventId,
               blobServer, stickerServer, videoEventJson, noteEventJson, sharedWith
        FROM claims WHERE id = :id
        """,
    )
    suspend fun byId(id: String): ClaimPublication?

    /**
     * Written with a targeted UPDATE rather than through the entity mapper: a
     * REPLACE of the whole row from the domain model would silently blank these
     * columns, because the domain [dev.forgesworn.skative.core.Claim] does not
     * carry them.
     */
    @Query(
        """
        UPDATE claims SET
            visibility = :visibility,
            publishedAt = :publishedAt,
            nostrEventJson = :eventJson,
            nostrEventId = :eventId,
            blobSha256 = :blobSha256,
            blobUrl = :blobUrl,
            stickerUrl = :stickerUrl,
            contentKeyHex = :contentKeyHex,
            publishedClipSha256 = :publishedClipSha256,
            videoEventId = :videoEventId,
            videoKind = :videoKind,
            noteEventId = :noteEventId,
            blobServer = :blobServer,
            stickerServer = :stickerServer,
            videoEventJson = CASE WHEN videoEventId IS :videoEventId THEN videoEventJson ELSE NULL END,
            noteEventJson = CASE WHEN noteEventId IS :noteEventId THEN noteEventJson ELSE NULL END
        WHERE id = :id
        """,
    )
    suspend fun setPublication(
        id: String,
        visibility: String,
        publishedAt: Long?,
        eventJson: String?,
        eventId: String?,
        blobSha256: String?,
        blobUrl: String?,
        stickerUrl: String?,
        contentKeyHex: String? = null,
        publishedClipSha256: String? = null,
        videoEventId: String? = null,
        videoKind: Int? = null,
        noteEventId: String? = null,
        blobServer: String? = null,
        stickerServer: String? = null,
    )

    /** The note's id, or null once its deletion is accepted; a signed copy kept beside it goes either way. */
    @Query("UPDATE claims SET noteEventId = :eventId, noteEventJson = NULL WHERE id = :id")
    suspend fun setNotePublication(id: String, eventId: String?)

    /**
     * A signed note about to be sent, written before it is (review 0.5.2,
     * M7): the id so a withdrawal can name it, the event so a retry after a
     * lost OK sends this one again rather than signing a second.
     */
    @Query("UPDATE claims SET noteEventId = :eventId, noteEventJson = :eventJson WHERE id = :id")
    suspend fun setSentNote(id: String, eventId: String, eventJson: String)

    /** A relay acknowledged the note: its signed copy is no longer needed. */
    @Query("UPDATE claims SET noteEventJson = NULL WHERE id = :id AND noteEventId = :eventId")
    suspend fun confirmNote(id: String, eventId: String)

    /**
     * The video event's id and kind, written after the 30580 has already been
     * recorded.
     *
     * Its own UPDATE because the two publishes are two network round trips: a
     * video that goes out a second after the claim must be recorded without
     * rewriting -- and possibly blanking -- everything [setPublication] owns.
     */
    @Query("UPDATE claims SET videoEventId = :eventId, videoKind = :kind, videoEventJson = NULL WHERE id = :id")
    suspend fun setVideoPublication(id: String, eventId: String?, kind: Int?)

    /** [setSentNote] for the NIP-71 video: written before it is sent (review 0.5.2, M7). */
    @Query("UPDATE claims SET videoEventId = :eventId, videoKind = :kind, videoEventJson = :eventJson WHERE id = :id")
    suspend fun setSentVideo(id: String, eventId: String, kind: Int, eventJson: String)

    /** A relay acknowledged the video: its signed copy is no longer needed. */
    @Query("UPDATE claims SET videoEventJson = NULL WHERE id = :id AND videoEventId = :eventId")
    suspend fun confirmVideo(id: String, eventId: String)

    /**
     * The blob a Friends publish has uploaded, written before a single gift
     * wrap goes out.
     *
     * Its own UPDATE for [setVideoPublication]'s reason, and for one more: the
     * upload and the delivery are separate round trips, and the delivery is
     * the one that fails. Recording the blob only once every friend has it
     * meant an attempt that died on the last wrap threw away a clip it had
     * already paid to encrypt and upload, and the retry uploaded a second
     * encrypted copy under a fresh nonce.
     */
    @Query(
        """
        UPDATE claims SET
            blobSha256 = :blobSha256,
            blobUrl = :blobUrl,
            stickerUrl = :stickerUrl,
            contentKeyHex = :contentKeyHex,
            publishedClipSha256 = :publishedClipSha256,
            blobServer = :blobServer,
            stickerServer = :stickerServer
        WHERE id = :id
        """,
    )
    suspend fun setBlob(
        id: String,
        blobSha256: String?,
        blobUrl: String?,
        stickerUrl: String?,
        contentKeyHex: String?,
        publishedClipSha256: String?,
        blobServer: String? = null,
        stickerServer: String? = null,
    )

    /**
     * The id of a 30580 that is about to be sent, written before it is: the
     * row must name what may reach a relay before it can. `publishedAt` stays
     * as it is, so an id with no `publishedAt` reads as "sent, unconfirmed".
     */
    @Query("UPDATE claims SET nostrEventId = :eventId WHERE id = :id")
    suspend fun setSentEventId(id: String, eventId: String)

    @Query("UPDATE claims SET visibility = :visibility WHERE id = :id")
    suspend fun setVisibility(id: String, visibility: String)

    /** Who a Friends share was sent to (review 0.5.2, M9), or null once its withdrawal is done. */
    @Query("UPDATE claims SET sharedWith = :sharedWith WHERE id = :id")
    suspend fun setSharedWith(id: String, sharedWith: String?)

    @Query("SELECT id FROM claims WHERE publishedAt IS NOT NULL")
    suspend fun publishedClaimIds(): List<String>
}

@Dao
interface SessionAttendeeDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(attendee: SessionAttendeeEntity)

    @Query("SELECT * FROM session_attendees WHERE sessionId = :sessionId")
    fun observeForSession(sessionId: String): Flow<List<SessionAttendeeEntity>>

    @Query("SELECT * FROM session_attendees WHERE pubkey = :pubkey")
    suspend fun forFriend(pubkey: String): List<SessionAttendeeEntity>

    @Query("DELETE FROM session_attendees WHERE sessionId = :sessionId AND pubkey = :pubkey")
    suspend fun remove(sessionId: String, pubkey: String)

    /** Who was there goes with the session, when an emptied one is swept away. */
    @Query("DELETE FROM session_attendees WHERE sessionId = :sessionId")
    suspend fun deleteForSession(sessionId: String)

    /** For the export. Nothing on a relay knows who the rider was standing with. */
    @Query("SELECT * FROM session_attendees")
    suspend fun all(): List<SessionAttendeeEntity>
}

/**
 * The Everyone feed's cache (decisions-v0.2 §14).
 *
 * Read newest-first and filtered in SQL rather than in the view model, because
 * the list is unbounded: what a relay sends is not what the rider is looking
 * at, and paging is what keeps "load older" from meaning "hold everything".
 */
@Dao
interface PublicFeedDao {
    @Query("DELETE FROM public_feed WHERE claimAddress = :address AND authorPubkey = :author AND createdAt <= :at")
    suspend fun deletePartBefore(address: String, author: String, at: Long)

    @Query("SELECT DISTINCT authorPubkey FROM public_feed WHERE partChapters IS NOT NULL")
    fun observePartAuthors(): Flow<List<String>>

    /**
     * The open feed's clips tagged with a brand (§17), newest first.
     *
     * Separators restored around the match for [RemoteClaimDao.observeTaggedWithBrand]'s
     * reason: one brand's clips must never land on another's page.
     */
    @Query(
        """
        SELECT * FROM public_feed
        WHERE ',' || brandIds || ',' LIKE '%,' || :brandId || ',%'
        ORDER BY createdAt DESC LIMIT :limit
        """,
    )
    fun observeTaggedWithBrand(brandId: String, limit: Int = 200): Flow<List<PublicFeedEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: PublicFeedEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rows: List<PublicFeedEntity>)

    /**
     * A page of the feed, newest first.
     *
     * [sport], [bailsOnly] and [sketchyOnly] are the chips; an empty [sport]
     * means All. The `sports` column is comma-joined, so the LIKE is
     * bracketed with commas on both sides to keep `bmx` from matching a
     * hypothetical `bmxfreestyle`.
     *
     * "Fails & Bails" is one chip over two outcomes (§20a), so the test names
     * them explicitly rather than asking "not landed": once §30 added a third
     * not-landed outcome, "not landed" would also mean sketchy, and the chip
     * would show a row its own name does not cover. Sketchy (§30) gets the
     * same explicit treatment, as its own chip.
     */
    @Query(
        """
        SELECT * FROM public_feed
        WHERE (:sport = '' OR (',' || sports || ',') LIKE ('%,' || :sport || ',%'))
          AND (:bailsOnly = 0 OR outcome IN ('bail', 'fail'))
          AND (:sketchyOnly = 0 OR outcome = 'sketchy')
          AND authorPubkey NOT IN (:muted)
        ORDER BY createdAt DESC
        LIMIT :limit
        """,
    )
    fun observePage(
        sport: String,
        bailsOnly: Boolean,
        sketchyOnly: Boolean,
        muted: List<String>,
        limit: Int,
    ): Flow<List<PublicFeedEntity>>

    @Query("SELECT * FROM public_feed WHERE id = :id")
    suspend fun byId(id: String): PublicFeedEntity?

    @Query("SELECT * FROM public_feed WHERE id = :id")
    fun observeClip(id: String): Flow<List<PublicFeedEntity>>

    /** The oldest `created_at` held, which is where "load older" carries on from. */
    @Query("SELECT MIN(createdAt) FROM public_feed")
    suspend fun oldestCreatedAt(): Long?

    @Query("SELECT DISTINCT authorPubkey FROM public_feed")
    suspend fun authors(): List<String>

    /** The authors of what is cached from [sinceSeconds] on: whose reports the app listens for. */
    @Query("SELECT DISTINCT authorPubkey FROM public_feed WHERE createdAt >= :sinceSeconds")
    suspend fun authorsSince(sinceSeconds: Long): List<String>

    /** [authorsSince] as a flow, for re-opening the report subscriptions when a new author turns up. */
    @Query("SELECT DISTINCT authorPubkey FROM public_feed WHERE createdAt >= :sinceSeconds")
    fun observeAuthorsSince(sinceSeconds: Long): Flow<List<String>>

    @Query("SELECT COUNT(*) FROM public_feed WHERE authorPubkey = :pubkey")
    suspend fun countByAuthor(pubkey: String): Int

    /**
     * The cached public item **by [author]** that is a claim's NIP-71 companion or the claim itself. The author is
     * part of the key: someone else's NIP-71 naming the address says nothing about the claim.
     */
    @Query("SELECT * FROM public_feed WHERE claimAddress = :address AND authorPubkey = :author ORDER BY createdAt DESC LIMIT 1")
    suspend fun byClaimAddress(address: String, author: String): PublicFeedEntity?

    @Query("DELETE FROM public_feed WHERE authorPubkey = :pubkey")
    suspend fun deleteByAuthor(pubkey: String)

    /**
     * Every row's id and age, for
     * [dev.forgesworn.skative.social.FeedRetention].
     *
     * The whole table, deliberately: it is bounded by the very rule this
     * feeds, so it is a few hundred rows, and having the decision in Kotlin is
     * what lets it be read and tested without a database.
     */
    @Query("SELECT id, createdAt FROM public_feed")
    suspend fun stamps(): List<dev.forgesworn.skative.social.FeedRetention.Stamp>

    @Query("DELETE FROM public_feed WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM public_feed")
    suspend fun clear()
}

/** The kind 0 cache behind the names in the feed. */
@Dao
interface ProfileDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: ProfileEntity)

    @Query("SELECT * FROM profiles")
    fun observeAll(): Flow<List<ProfileEntity>>

    @Query("SELECT * FROM profiles WHERE pubkey = :pubkey")
    suspend fun byPubkey(pubkey: String): ProfileEntity?

    /** Whoever this device has asked about since [since], so a refresh can skip them. */
    @Query("SELECT pubkey FROM profiles WHERE fetchedAt >= :since")
    suspend fun freshSince(since: Long): List<String>

    /** Names for people no longer anywhere in the feed. Nothing else reads this table. */
    @Query("DELETE FROM profiles WHERE pubkey NOT IN (SELECT authorPubkey FROM public_feed)")
    suspend fun pruneOrphans()

    @Query("DELETE FROM profiles")
    suspend fun clear()
}

// ---- trains (decisions-v0.2 §15) --------------------------------------------

/**
 * A train with everything drawn beside it: its segments, in timeline order.
 *
 * Room fills the relation, so "the train and its five segments" is one query
 * rather than six, and the ordering is the timeline's rather than insertion's.
 */
data class TrainWithSegments(
    @Embedded val train: TrainEntity,
    @Relation(parentColumn = "id", entityColumn = "trainId")
    val segments: List<TrainSegmentEntity>,
)

/**
 * Trains, written at rather than rewritten.
 *
 * `train_segments` cascades on `trains`, and SQLite's REPLACE is a DELETE
 * followed by an INSERT -- so an `@Insert(REPLACE)` of a train that already
 * exists takes every segment with it. That is not a hypothetical: publishing a
 * train and writing its whole-run clip id both went through one, and both
 * emptied the run they had just recorded.
 *
 * So [insert] is for a train that does not exist yet, and every other write
 * here is a targeted UPDATE of the columns it names. Nothing in this DAO ever
 * replaces a row.
 */
@Dao
interface TrainDao {
    /**
     * A train that is new.
     *
     * IGNORE rather than REPLACE: the one caller is a save of a train just
     * minted, and if that id somehow exists then the right answer is to leave
     * the existing run and its segments alone rather than to delete them.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(train: TrainEntity)

    /**
     * Everything about a train the domain [dev.forgesworn.skative.core.Train]
     * carries, and nothing else.
     *
     * Named column by column rather than as an `@Update` of the whole entity
     * because the row holds things the domain type does not -- the reusable
     * Friends blob and its key -- and an entity-shaped write would blank them
     * on every save, which is the same bug one table over.
     */
    @Query(
        """
        UPDATE trains SET
            sport = :sport,
            spotId = :spotId,
            contextId = :contextId,
            sessionId = :sessionId,
            clipId = :clipId,
            visibility = :visibility,
            publishedAt = :publishedAt,
            videoEventId = :videoEventId,
            videoKind = :videoKind,
            brandIds = :brandIds
        WHERE id = :id
        """,
    )
    suspend fun updateDetails(
        id: String,
        sport: String,
        spotId: String?,
        contextId: String,
        sessionId: String,
        clipId: String?,
        visibility: String,
        publishedAt: Long?,
        videoEventId: String?,
        videoKind: Int?,
        brandIds: String,
    )

    /**
     * Where a published train went, written after the relays took it.
     *
     * [videoEventId] and [videoKind] are written unconditionally, so a caller
     * that has no answer for them must pass the row's own back rather than let
     * the defaults blank it -- `ClaimPublicationDao.setPublication`'s rule and
     * for the same reason. A Public train re-shared to Friends used to lose
     * the only record of the video's id, which is the one handle a withdrawal
     * has to name.
     */
    @Query(
        """
        UPDATE trains SET
            visibility = :visibility,
            publishedAt = :publishedAt,
            videoEventId = :videoEventId,
            videoKind = :videoKind,
            videoEventJson = NULL
        WHERE id = :id
        """,
    )
    suspend fun setPublication(
        id: String,
        visibility: String,
        publishedAt: Long?,
        videoEventId: String? = null,
        videoKind: Int? = null,
    )

    /**
     * A Public train's signed video, written before it is sent (review 0.5.2,
     * M7): the id so a withdrawal can name it, the event so a retry after a
     * lost OK sends this one again. `publishedAt` stays as it is until a relay
     * answers, and [setPublication] drops the signed copy.
     */
    @Query("UPDATE trains SET videoEventId = :eventId, videoKind = :kind, videoEventJson = :eventJson WHERE id = :id")
    suspend fun setSentVideo(id: String, eventId: String, kind: Int, eventJson: String)

    /**
     * The tier alone, written the moment the rider taps it (§9).
     *
     * Its own UPDATE because the tap and the publish are minutes apart: the
     * train view has to show what was asked for straight away, and the
     * publish that follows may never happen at all.
     */
    @Query("UPDATE trains SET visibility = :visibility WHERE id = :id")
    suspend fun setVisibility(id: String, visibility: String)

    /** [ClaimPublicationDao.setSharedWith] for a train. */
    @Query("UPDATE trains SET sharedWith = :sharedWith WHERE id = :id")
    suspend fun setSharedWith(id: String, sharedWith: String?)

    /** The whole-run clip, the moment it has been written to disk. */
    @Query("UPDATE trains SET clipId = :clipId WHERE id = :id")
    suspend fun setClipId(id: String, clipId: String?)

    /**
     * The blob a Friends train went out as, and the key that opens it (§15).
     *
     * Its own UPDATE beside [setPublication] rather than part of it, because
     * the two answer different questions and a Public train has an answer to
     * one and not the other. Never a REPLACE: `train_segments` cascades on
     * `trains`, so an entity-shaped write of a train that exists takes the
     * whole run with it.
     */
    @Query(
        """
        UPDATE trains SET
            blobUrl = :blobUrl,
            blobHash = :blobHash,
            contentKeyHex = :contentKeyHex,
            stickerUrl = :stickerUrl,
            stickerHash = :stickerHash,
            publishedClipSha256 = :publishedClipSha256,
            blobServer = :blobServer,
            stickerServer = :stickerServer
        WHERE id = :id
        """,
    )
    suspend fun setBlob(
        id: String,
        blobUrl: String?,
        blobHash: String?,
        contentKeyHex: String?,
        stickerUrl: String?,
        stickerHash: String?,
        publishedClipSha256: String?,
        blobServer: String? = null,
        stickerServer: String? = null,
    )

    /**
     * The source videos the trains are cut from (§25m's auto-keep).
     *
     * A train is several segments out of one take, so a take with a train on
     * it is unfinished business and the sweep leaves it alone -- however long
     * the rider takes to tag the rest of the run.
     */
    @Query("SELECT DISTINCT sourceVideoId FROM trains")
    suspend fun sourceVideoIds(): List<String>

    @Transaction
    @Query("SELECT * FROM trains ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<TrainWithSegments>>

    @Transaction
    @Query("SELECT * FROM trains WHERE sport = :sport ORDER BY createdAt DESC")
    fun observeBySport(sport: String): Flow<List<TrainWithSegments>>

    @Transaction
    @Query("SELECT * FROM trains WHERE id = :id")
    fun observeById(id: String): Flow<TrainWithSegments?>

    @Transaction
    @Query("SELECT * FROM trains WHERE id = :id")
    suspend fun byId(id: String): TrainWithSegments?

    @Query("DELETE FROM trains WHERE id = :id")
    suspend fun delete(id: String)

    /** Whether a session still has a train in it, before it is tidied away. */
    @Query("SELECT COUNT(*) FROM trains WHERE sessionId = :sessionId")
    suspend fun countInSession(sessionId: String): Int

    /** For the export. */
    @Query("SELECT * FROM trains")
    suspend fun all(): List<TrainEntity>
}

@Dao
interface TrainSegmentDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(segment: TrainSegmentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(segments: List<TrainSegmentEntity>)

    @Query("SELECT * FROM train_segments WHERE trainId = :trainId ORDER BY startMs, endMs, id")
    suspend fun forTrain(trainId: String): List<TrainSegmentEntity>

    @Query("SELECT * FROM train_segments WHERE id = :id")
    suspend fun byId(id: String): TrainSegmentEntity?

    /**
     * The segment an acceptance answers.
     *
     * By offer id alone: an offer id is a UUID this device minted, so it names
     * one segment of one train and nothing else on the phone.
     */
    @Query("SELECT * FROM train_segments WHERE offerId = :offerId LIMIT 1")
    suspend fun byOfferId(offerId: String): TrainSegmentEntity?

    /**
     * Forgets a claim that no longer exists.
     *
     * Deleting a clip out of the bag leaves the segment it came from pointing
     * at nothing, and a train view saying "in your bag" about a clip that is
     * not. Clearing the id also makes the segment outstanding again
     * ([dev.forgesworn.skative.social.TrainSavePlan]), so Retry can cut it
     * afresh -- which is what a rider who deleted it by mistake wants.
     */
    @Query("UPDATE train_segments SET claimId = NULL WHERE claimId = :claimId")
    suspend fun clearClaim(claimId: String)

    @Query("DELETE FROM train_segments WHERE id = :id")
    suspend fun delete(id: String)

    /** For the export. */
    @Query("SELECT * FROM train_segments")
    suspend fun all(): List<TrainSegmentEntity>
}

/** A line with its segments, in the line's order (decisions-v0.2 §25o). */
data class LineWithSegments(
    @Embedded val line: LineEntity,
    @Relation(parentColumn = "id", entityColumn = "lineId")
    val segments: List<LineSegmentEntity>,
)

/**
 * Lines (decisions-v0.2 §25o), written at and never replaced: `line_segments`
 * cascades on `lines`, so a REPLACE of a line takes its tricks with it, which
 * is the lesson [TrainDao] already carries.
 */
@Dao
interface LineDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(line: LineEntity)

    @Transaction
    @Query("SELECT * FROM lines ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<LineWithSegments>>

    @Transaction
    @Query("SELECT * FROM lines WHERE id = :id")
    fun observeById(id: String): Flow<LineWithSegments?>

    @Transaction
    @Query("SELECT * FROM lines WHERE id = :id")
    suspend fun byId(id: String): LineWithSegments?

    @Query("DELETE FROM lines WHERE id = :id")
    suspend fun delete(id: String)

    /** Whether a session still has a line in it, before it is tidied away. */
    @Query("SELECT COUNT(*) FROM lines WHERE sessionId = :sessionId")
    suspend fun countInSession(sessionId: String): Int

    /** The source videos lines are cut from, kept like a train's while the line exists. */
    @Query("SELECT DISTINCT sourceVideoId FROM lines")
    suspend fun sourceVideoIds(): List<String>

    /** How many tricks a line has, for "Part of a line (3 tricks)" on a clip's sheet. */
    @Query("SELECT COUNT(*) FROM line_segments WHERE lineId = :lineId")
    suspend fun trickCount(lineId: String): Int

    /** For the export. */
    @Query("SELECT * FROM lines")
    suspend fun all(): List<LineEntity>
}

@Dao
interface LineSegmentDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(segment: LineSegmentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(segments: List<LineSegmentEntity>)

    @Query("SELECT * FROM line_segments WHERE lineId = :lineId ORDER BY startMs, endMs, idx, id")
    suspend fun forLine(lineId: String): List<LineSegmentEntity>

    @Query("SELECT * FROM line_segments WHERE id = :id")
    suspend fun byId(id: String): LineSegmentEntity?

    /**
     * Forgets a claim that no longer exists, like [TrainSegmentDao.clearClaim]:
     * the trick is outstanding again, so a Retry can cut it afresh.
     */
    @Query("UPDATE line_segments SET claimId = NULL WHERE claimId = :claimId")
    suspend fun clearClaim(claimId: String)

    /** For the export. */
    @Query("SELECT * FROM line_segments")
    suspend fun all(): List<LineSegmentEntity>
}

/**
 * The offers inbox (decisions-v0.2 §15).
 *
 * Expired offers are filtered in SQL rather than in the view model because the
 * rule is a date comparison and the list is the rider's inbox: an offer that
 * lapsed while the app was closed should never appear at all, not appear and
 * then vanish.
 */
@Dao
interface ClipOfferDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(offer: ClipOfferEntity)

    @Query("SELECT * FROM clip_offers WHERE id = :id")
    suspend fun byId(id: String): ClipOfferEntity?

    @Query(
        """
        SELECT * FROM clip_offers
        WHERE state = 'PENDING' AND (createdAt + :expirySeconds) > :nowSeconds
        ORDER BY createdAt DESC
        """,
    )
    fun observePending(nowSeconds: Long, expirySeconds: Long): Flow<List<ClipOfferEntity>>

    /** [observePending], read once: for the inbox check (§25d), which has no screen to watch a Flow. */
    @Query(
        """
        SELECT * FROM clip_offers
        WHERE state = 'PENDING' AND (createdAt + :expirySeconds) > :nowSeconds
        ORDER BY createdAt DESC
        """,
    )
    suspend fun pending(nowSeconds: Long, expirySeconds: Long): List<ClipOfferEntity>

    @Query("SELECT * FROM clip_offers ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<ClipOfferEntity>>

    @Query("UPDATE clip_offers SET state = :state, claimId = :claimId, contentKeyHex = :key WHERE id = :id")
    suspend fun setState(id: String, state: String, claimId: String?, key: String?)

    /**
     * The offer the rider accepted to make this claim, if it was one.
     *
     * Read when the claim is deleted: the row would otherwise keep pointing at
     * a claim that is gone, in state ACCEPTED, holding the content key for a
     * clip nothing renders.
     */
    @Query("SELECT * FROM clip_offers WHERE claimId = :claimId")
    suspend fun byClaim(claimId: String): List<ClipOfferEntity>

    @Query("UPDATE clip_offers SET stickerPath = :path WHERE id = :id")
    suspend fun setStickerPath(id: String, path: String?)

    @Query("DELETE FROM clip_offers WHERE id = :id")
    suspend fun delete(id: String)

    /** For the export. */
    @Query("SELECT * FROM clip_offers")
    suspend fun all(): List<ClipOfferEntity>
}

/**
 * The sponsorships this device has resolved (decisions-v0.2 §17).
 *
 * Written whole per rider by [dev.forgesworn.skative.data.SponsorshipRepository]:
 * a resolve is the complete answer for one rider, so the old rows for that
 * rider go and the new ones land in one transaction. Anything less and a
 * revoked sponsorship would survive as a row nothing ever came back to
 * delete.
 */
@Dao
interface SponsorshipDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rows: List<SponsorshipEntity>)

    @Query("DELETE FROM sponsorships WHERE riderPubkey = :riderPubkey")
    suspend fun deleteForRider(riderPubkey: String)

    @Query("SELECT * FROM sponsorships ORDER BY brandId")
    fun observeAll(): Flow<List<SponsorshipEntity>>

    @Query("SELECT * FROM sponsorships WHERE riderPubkey = :riderPubkey ORDER BY brandId")
    fun observeForRider(riderPubkey: String): Flow<List<SponsorshipEntity>>

    /** The brand's team: everybody a proof says rides for it. */
    @Query("SELECT * FROM sponsorships WHERE brandId = :brandId ORDER BY riderPubkey")
    fun observeForBrand(brandId: String): Flow<List<SponsorshipEntity>>

    @Query("SELECT * FROM sponsorships")
    suspend fun all(): List<SponsorshipEntity>
}

/** The kind 31000s a "rides for" rests on, so a badge never outlives its proof (§17). */
@Dao
interface SponsorAttestationDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: SponsorAttestationEntity)

    @Query("SELECT * FROM sponsor_attestations")
    suspend fun all(): List<SponsorAttestationEntity>

    /**
     * The oldest slots, once the table has more than a device needs.
     *
     * Attestations arrive for the riders `#p` asks about, so the table is
     * naturally small -- but a relay is a stranger, and an unbounded table
     * filled by one is a table somebody else decides the size of.
     */
    @Query("SELECT slot FROM sponsor_attestations ORDER BY createdAt DESC LIMIT -1 OFFSET :keep")
    suspend fun slotsBeyond(keep: Int): List<String>

    @Query("DELETE FROM sponsor_attestations WHERE slot IN (:slots)")
    suspend fun deleteSlots(slots: List<String>)
}

/**
 * What has been said about coaches (decisions-v0.2 §21d).
 *
 * Read whole, or by coach, or by spot: a coach's listing needs everything
 * about one pubkey, and a spot's "Coaching here" needs everything about one
 * place. Neither query filters on the signer -- that is `CoachTrust`'s, at
 * read time, against tables that change.
 */
@Dao
interface CoachAttestationDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: CoachAttestationEntity)

    @Query("SELECT * FROM coach_attestations")
    fun observeAll(): Flow<List<CoachAttestationEntity>>

    @Query("SELECT * FROM coach_attestations")
    suspend fun all(): List<CoachAttestationEntity>

    @Query("SELECT DISTINCT coachPubkey FROM coach_attestations")
    suspend fun coachPubkeys(): List<String>

    @Query("DELETE FROM coach_attestations WHERE slot = :slot")
    suspend fun deleteSlot(slot: String)

    /**
     * The oldest rows, once the table has more than a device needs.
     *
     * Attestations arrive for the coaches this device asks about, so the table
     * is naturally small -- but a relay is a stranger, and an unbounded table
     * filled by one is a table somebody else decides the size of.
     */
    @Query("SELECT slot FROM coach_attestations ORDER BY createdAt DESC LIMIT -1 OFFSET :keep")
    suspend fun slotsBeyond(keep: Int): List<String>

    @Query("DELETE FROM coach_attestations WHERE slot IN (:slots)")
    suspend fun deleteSlots(slots: List<String>)
}

/** The brands' own `/.well-known/skative.json`, cached and re-fetched daily (§17). */
@Dao
interface BrandWellKnownDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: BrandWellKnownEntity)

    @Query("SELECT * FROM brand_wellknown WHERE brandId = :brandId")
    suspend fun byId(brandId: String): BrandWellKnownEntity?

    @Query("SELECT * FROM brand_wellknown")
    suspend fun all(): List<BrandWellKnownEntity>

    @Query("SELECT * FROM brand_wellknown")
    fun observeAll(): Flow<List<BrandWellKnownEntity>>

    @Query("DELETE FROM brand_wellknown WHERE brandId = :brandId")
    suspend fun delete(brandId: String)
}

/** "Will you sponsor me": the requests a brand's verified owner has received (§17). */
@Dao
interface SponsorRequestDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(row: SponsorRequestEntity)

    @Query("SELECT * FROM sponsor_requests WHERE id = :id")
    suspend fun byId(id: String): SponsorRequestEntity?

    @Query("SELECT * FROM sponsor_requests WHERE brandId = :brandId ORDER BY createdAt DESC")
    fun observeForBrand(brandId: String): Flow<List<SponsorRequestEntity>>

    @Query("UPDATE sponsor_requests SET state = :state WHERE id = :id")
    suspend fun setState(id: String, state: String)

    @Query("SELECT * FROM sponsor_requests")
    suspend fun all(): List<SponsorRequestEntity>
}

@Dao
interface HeldGiftWrapDao {
    /** Keeps a wrap to open later. One already held stays as it was. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun hold(wrap: HeldGiftWrapEntity)

    /** What is waiting for [recipientPubkey], oldest first. */
    @Query("SELECT * FROM held_gift_wraps WHERE recipientPubkey = :recipientPubkey ORDER BY heldAt, rowid")
    suspend fun forRecipient(recipientPubkey: String): List<HeldGiftWrapEntity>

    /** How many are waiting for [recipientPubkey]: a count, with nothing opened. */
    @Query("SELECT COUNT(*) FROM held_gift_wraps WHERE recipientPubkey = :recipientPubkey COLLATE NOCASE")
    suspend fun countFor(recipientPubkey: String): Int

    @Query("SELECT * FROM held_gift_wraps WHERE id = :id")
    suspend fun byId(id: String): HeldGiftWrapEntity?

    @Update
    suspend fun update(wrap: HeldGiftWrapEntity)

    @Query("DELETE FROM held_gift_wraps WHERE id = :id")
    suspend fun delete(id: String)

    /** Lets [id] go only if it was held for [recipientPubkey]; one held for another login stays. */
    @Query("DELETE FROM held_gift_wraps WHERE id = :id AND recipientPubkey = :recipientPubkey COLLATE NOCASE")
    suspend fun deleteFor(id: String, recipientPubkey: String)

    /**
     * Keeps the newest [keepNewest] and lets the rest go.
     *
     * A bound, not a policy: a phone whose Signet has been quiet for weeks
     * would otherwise keep every wrap anybody sent it, including the ones a
     * stranger addressed to it by the thousand.
     */
    @Query(
        """
        DELETE FROM held_gift_wraps
        WHERE id NOT IN (SELECT id FROM held_gift_wraps ORDER BY heldAt DESC, rowid DESC LIMIT :keepNewest)
        """,
    )
    suspend fun trim(keepNewest: Int)
}

@Dao
interface RemoteWithdrawalDao {
    @Query("SELECT * FROM remote_withdrawals")
    suspend fun all(): List<RemoteWithdrawalEntity>
    @Query("SELECT * FROM remote_withdrawals WHERE owner = :owner AND address = :address")
    suspend fun byAddress(owner: String, address: String): RemoteWithdrawalEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: RemoteWithdrawalEntity)

    @Query("DELETE FROM remote_withdrawals WHERE owner = :owner AND address = :address")
    suspend fun delete(owner: String, address: String)

    @Query("DELETE FROM remote_withdrawals WHERE recordedAt < :before")
    suspend fun prune(before: Long)

    @Query("DELETE FROM remote_withdrawals WHERE owner = :owner AND address NOT IN (SELECT address FROM remote_withdrawals WHERE owner = :owner ORDER BY recordedAt DESC, address DESC LIMIT :keep)")
    suspend fun trim(owner: String, keep: Int)
}

/** Revocations and withdrawals of addressable slots, kept against replays ([ReplaceableTombstoneEntity]). */
@Dao
interface ReplaceableTombstoneDao {
    @Query("SELECT * FROM replaceable_tombstones WHERE slot = :slot")
    suspend fun bySlot(slot: String): ReplaceableTombstoneEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: ReplaceableTombstoneEntity)

    @Query("DELETE FROM replaceable_tombstones WHERE slot = :slot")
    suspend fun delete(slot: String)

    /**
     * Keeps the newest [keep] rows. A table strangers can add to is a table
     * somebody else decides the size of, so it is capped like the rest.
     */
    @Query("DELETE FROM replaceable_tombstones WHERE slot NOT IN (SELECT slot FROM replaceable_tombstones ORDER BY recordedAt DESC, slot DESC LIMIT :keep)")
    suspend fun trim(keep: Int)
}
