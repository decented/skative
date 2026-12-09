package dev.forgesworn.skative.data.db

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The migrations, actually run (review round 3).
 *
 * Until this test there was nothing anywhere that executed a line of migration
 * SQL: [SkativeDatabaseMigrationsTest] checks that a migration for every
 * version *exists*, which is a different and much weaker claim than that the
 * chain of them arrives at the schema this build compiles against. A rider
 * upgrading is the only person who would have found out otherwise, and by then
 * the app would already have refused to open their scrapbook.
 *
 * So: build version 1 by hand, run every migration [SkativeDatabase.MIGRATIONS]
 * holds, and compare the result against a database Room creates fresh at the
 * current version. The two must have the same tables, the same columns and the
 * same indices.
 *
 * Column *defaults* are deliberately not compared. A migration's `DEFAULT` is
 * how it backfills the rows already on the device -- `origin DEFAULT 'import'`
 * says every source video that existed before §16 was an import -- while a
 * freshly created table has no such history to state. Room does not validate
 * them in that direction either, for the same reason.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SkativeSchemaMigrationTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `every migration run in turn arrives at the schema this build compiles against`() {
        val migrated = migratedFromVersionOne()
        val fresh = freshlyCreated()

        // Two empty schemas would compare equal and prove nothing.
        assertTrue(fresh.size > 20, "Room created ${fresh.size} tables; something is wrong with the comparison")
        assertEquals(fresh.keys, migrated.keys, "the migrated database does not hold the same tables")
        fresh.keys.sorted().forEach { table ->
            assertEquals(
                fresh.getValue(table).columns,
                migrated.getValue(table).columns,
                "`$table` has different columns after migrating than when Room creates it",
            )
            assertEquals(
                fresh.getValue(table).indices,
                migrated.getValue(table).indices,
                "`$table` has different indices after migrating than when Room creates it",
            )
        }
    }

    @Test
    fun `a version 1 scrapbook keeps its claims all the way to the current version`() {
        val (helper, db) = openHelper("migrated-rows.db")
        try {
            createVersionOne(db)
            db.execSQL(
                """
                INSERT INTO claims (id, sport, trickId, contextId, modifierIds, variantKey, label, clipId,
                                    sessionId, performedAt, claimedAt, publishedAt, visibility, spotId,
                                    filmedByPubkey, caption, outcome)
                VALUES ('claim-1', 'skate', 'ollie', 'flat', '', 'skate|ollie|flat|', 'Ollie', 'clip-1',
                        'session-1', 1, 2, NULL, 'PRIVATE', NULL, NULL, 'first go', 'LANDED')
                """.trimIndent(),
            )

            runMigrations(db)

            db.query("SELECT label, caption, brandIds FROM claims WHERE id = 'claim-1'").use { cursor ->
                assertEquals(1, cursor.count, "the rider's claim did not survive the upgrade")
                cursor.moveToFirst()
                assertEquals("Ollie", cursor.getString(0))
                assertEquals("first go", cursor.getString(1))
                assertEquals("", cursor.getString(2), "a claim from before brands existed is tagged with none")
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun `a friend's bail keeps its outcome and its content key across schema 24`() {
        // §20a turned `remote_claims.isBail` into an `outcome` string, which
        // meant rebuilding the table -- and that table holds the content keys
        // a friend's encrypted clip is useless without. An INSERT...SELECT
        // that quietly dropped a column would look exactly like nothing
        // happening until a rider tried to watch one.
        val (helper, db) = openHelper("remote-claims-24.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 23 }
                .forEach { it.migrate(db) }

            db.execSQL(
                """
                INSERT INTO remote_claims (address, authorPubkey, claimId, eventId, eventJson, sport, trickId,
                                           contextId, modifierIds, label, performed, caption, visibility,
                                           clipHash, clipUrl, imageUrl, contentHash, contentKeyHex, chunkSize,
                                           geohash, spotId, isBail, brandIds, createdAt, receivedAt)
                VALUES ('30580:aa:claim-9', 'aa', 'claim-9', 'ev-1', '{}', 'skate', 'kickflip',
                        'flat', '', 'Kickflip', '2026-09-07', 'slammed', 'friends',
                        'cc', 'https://blossom.example/cc', NULL, 'dd', 'ffff', 65536,
                        'gcpuv', 'spot-1', 1, '', 1, 2)
                """.trimIndent(),
            )

            SkativeDatabase.MIGRATION_23_24.migrate(db)

            db.query("SELECT outcome, contentKeyHex, chunkSize FROM remote_claims WHERE address = '30580:aa:claim-9'")
                .use { cursor ->
                    assertEquals(1, cursor.count, "the friend's claim did not survive the rebuild")
                    cursor.moveToFirst()
                    assertEquals("bail", cursor.getString(0), "a bail came back as something else")
                    assertEquals("ffff", cursor.getString(1), "the content key was dropped, so the clip is lost")
                    assertEquals(65536, cursor.getInt(2))
                }
        } finally {
            helper.close()
        }
    }

    @Test
    fun `a friend's landed claim reads as landed after the rebuild`() {
        val (helper, db) = openHelper("remote-claims-24-landed.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 23 }
                .forEach { it.migrate(db) }
            db.execSQL(
                """
                INSERT INTO remote_claims (address, authorPubkey, claimId, eventId, eventJson, sport, trickId,
                                           contextId, modifierIds, label, performed, caption, visibility,
                                           clipHash, clipUrl, imageUrl, contentHash, contentKeyHex, chunkSize,
                                           geohash, spotId, isBail, brandIds, createdAt, receivedAt)
                VALUES ('30580:bb:claim-1', 'bb', 'claim-1', NULL, '{}', 'skate', 'ollie',
                        'flat', '', 'Ollie', '2026-09-07', '', 'public',
                        NULL, NULL, NULL, 'ee', NULL, NULL,
                        NULL, NULL, 0, '', 1, 2)
                """.trimIndent(),
            )

            SkativeDatabase.MIGRATION_23_24.migrate(db)

            db.query("SELECT outcome FROM remote_claims WHERE address = '30580:bb:claim-1'").use { cursor ->
                cursor.moveToFirst()
                assertEquals("landed", cursor.getString(0))
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun `an event on the device before it could be cancelled survives schema 25 uncancelled`() {
        // §18i added `status` and `cancelReason` to a table that is a cache of
        // what the relays sent, so nothing is rebuilt and nothing is
        // backfilled: every event already on a rider's phone is simply not
        // cancelled, and has to still be there and still read that way. A
        // migration that dropped or rewrote the row would take the rider's
        // Saturday out of their diary.
        val (helper, db) = openHelper("events-24-25.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 24 }
                .forEach { it.migrate(db) }
            db.execSQL(
                """
                INSERT INTO events (address, eventId, eventJson, authorPubkey, identifier, kind, title, summary,
                                    description, image, location, startText, endText, startTzid, endTzid,
                                    startsAt, endsAt, type, sports, spotId, spotAddress, geohash, urls, prices,
                                    createdAt, receivedAt, pending, audiences, source, series)
                VALUES ('31922:aa:unit23:womens:2026-09-13', 'ev-1', '{}', 'aa', 'unit23:womens:2026-09-13',
                        31922, 'Women & girls session', NULL, 'Every Sunday', NULL, 'Unit 23',
                        '2026-09-13', NULL, NULL, NULL, 1789000000, NULL, 'session', 'skate',
                        'osm:way:123456', NULL, 'gcw2j0mv', '', NULL, 1788000000, 1788000001, 0,
                        '', NULL, NULL)
                """.trimIndent(),
            )

            SkativeDatabase.MIGRATION_24_25.migrate(db)

            db.query("SELECT title, status, cancelReason FROM events WHERE address = '31922:aa:unit23:womens:2026-09-13'")
                .use { cursor ->
                    assertEquals(1, cursor.count, "the rider's event did not survive the upgrade")
                    cursor.moveToFirst()
                    assertEquals("Women & girls session", cursor.getString(0))
                    assertTrue(cursor.isNull(1), "an event from before §18i is not cancelled, it is unknown")
                    assertTrue(cursor.isNull(2))
                }
        } finally {
            helper.close()
        }
    }

    /**
     * An offer that arrived before §20a's outcome tag existed keeps everything
     * it had, and reads as landed.
     *
     * A clip offer holds the content key without which a friend's encrypted
     * clip is a file nobody can open, so a column added by rebuilding the
     * table -- rather than by an ALTER -- would look exactly like nothing
     * happening until the rider tapped Accept. And "landed" is the right
     * default rather than a convenient one: the offer genuinely said nothing,
     * and saying nothing has always meant landed.
     */
    @Test
    fun `a clip offer from before the outcome tag survives schema 26 as landed`() {
        val (helper, db) = openHelper("clip-offers-26.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 25 }
                .forEach { it.migrate(db) }

            db.execSQL(
                """
                INSERT INTO clip_offers (id, filmerPubkey, sport, trickId, contextId, modifierIds, label,
                                         performed, spotId, trainId, startMs, endMs, blobHash, blobUrl,
                                         imageUrl, imageHash, contentKeyHex, chunkSize, caption, state,
                                         createdAt, receivedAt, claimId, stickerPath)
                VALUES ('offer-1', 'ff', 'skate', 'kickflip', 'flat', '', 'Kickflip on Flat ground',
                        '2026-09-07', NULL, 'train-1', 0, 3000, 'aa', 'https://example.test/blob',
                        NULL, NULL, 'bbbb', 65536, 'yours mate', 'PENDING',
                        1800000000, 1800000001, NULL, NULL)
                """.trimIndent(),
            )

            SkativeDatabase.MIGRATION_25_26.migrate(db)

            db.query("SELECT outcome, contentKeyHex, caption FROM clip_offers WHERE id = 'offer-1'")
                .use { cursor ->
                    assertEquals(1, cursor.count, "the offer did not survive the upgrade")
                    cursor.moveToFirst()
                    assertEquals("landed", cursor.getString(0))
                    assertEquals("bbbb", cursor.getString(1), "the content key went, so the clip is lost")
                    assertEquals("yours mate", cursor.getString(2))
                }
        } finally {
            helper.close()
        }
    }

    /**
     * §38: every source video already on the phone comes through schema 37
     * as not waiting to be sorted -- nothing before it was a quick keep.
     */
    @Test
    fun `a roll from before schema 37 is not waiting in to sort`() {
        val (helper, db) = openHelper("quick-keep-37.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 36 }
                .forEach { it.migrate(db) }

            db.execSQL(
                """
                INSERT INTO source_videos (id, sha256, capturedAt, durationMs, width, height, deviceMake,
                                           deviceModel, contentUri, origin)
                VALUES ('roll-1', 'aa', 1800000000, 15000, 1080, 1920, NULL, NULL, 'file:///takes/roll-1.mp4', 'roll')
                """.trimIndent(),
            )

            SkativeDatabase.MIGRATION_36_37.migrate(db)

            db.query("SELECT origin, quickKeepRoll FROM source_videos WHERE id = 'roll-1'").use { cursor ->
                assertEquals(1, cursor.count, "the roll did not survive the upgrade")
                cursor.moveToFirst()
                assertEquals("roll", cursor.getString(0))
                assertTrue(cursor.isNull(1), "an old roll must not appear in To sort")
            }
        } finally {
            helper.close()
        }
    }

    /**
     * §42: an offer and a clip already on the phone come through schema 38 as
     * what they were -- a segment-only offer and an ordinary clip whose file is
     * the claim -- with their content keys intact.
     */
    @Test
    fun `an offer and a clip from before schema 38 stay segment-only and whole`() {
        val (helper, db) = openHelper("whole-train-38.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 37 }
                .forEach { it.migrate(db) }

            db.execSQL(
                """
                INSERT INTO clip_offers (id, filmerPubkey, sport, trickId, contextId, modifierIds, label,
                                         performed, spotId, trainId, startMs, endMs, blobHash, blobUrl,
                                         imageUrl, imageHash, contentKeyHex, chunkSize, caption, outcome, state,
                                         createdAt, receivedAt, claimId, stickerPath)
                VALUES ('offer-1', 'ff', 'skate', 'kickflip', 'flat', '', 'Kickflip on Flat ground',
                        '2026-09-07', NULL, 'train-1', 0, 3000, 'aa', 'https://example.test/blob',
                        NULL, NULL, 'bbbb', 65536, '', 'landed', 'PENDING',
                        1800000000, 1800000001, NULL, NULL)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO source_videos (id, sha256, capturedAt, durationMs, width, height, deviceMake,
                                           deviceModel, contentUri, origin)
                VALUES ('source-1', 'aa', 1800000000, 15000, 1080, 1920, NULL, NULL, NULL, 'import')
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO clips (id, sourceVideoId, trimStartMs, trimEndMs, filePath, thumbnailPath,
                                   stickerFrameMs, stickerCropX, stickerCropY, stickerCropSize, sha256, createdAt)
                VALUES ('clip-1', 'source-1', 1000, 4000, '/clips/clip-1.mp4', '/thumbs/clip-1.jpg',
                        1500, 0.2, 0.2, 0.6, 'cc', 1)
                """.trimIndent(),
            )

            SkativeDatabase.MIGRATION_37_38.migrate(db)

            db.query("SELECT contentKeyHex, chapters FROM clip_offers WHERE id = 'offer-1'").use { cursor ->
                assertEquals(1, cursor.count, "the offer did not survive the upgrade")
                cursor.moveToFirst()
                assertEquals("bbbb", cursor.getString(0), "the content key went, so the clip is lost")
                assertTrue(cursor.isNull(1), "an old offer is segment-only, not a whole train")
            }
            db.query("SELECT trimStartMs, trimEndMs, fileStartMs, chapters FROM clips WHERE id = 'clip-1'").use { cursor ->
                assertEquals(1, cursor.count)
                cursor.moveToFirst()
                assertEquals(1000, cursor.getLong(0))
                assertEquals(4000, cursor.getLong(1))
                assertTrue(cursor.isNull(2), "an existing clip's file is its claim")
                assertTrue(cursor.isNull(3))
            }
        } finally {
            helper.close()
        }
    }

    /**
     * §45: a job waiting from before schema 39 was queued as whoever the
     * phone was then, and must not go out as whoever is logged in now. It is
     * dropped; a finished one stays as the log, with nobody to run it as.
     */
    @Test
    fun `a job still waiting from before schema 39 is dropped and a finished one kept`() {
        val (helper, db) = openHelper("outbox-pubkey-39.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 38 }
                .forEach { it.migrate(db) }

            listOf("waiting" to "PENDING", "interrupted" to "RUNNING", "failed" to "FAILED", "done" to "DONE")
                .forEach { (id, state) ->
                    db.execSQL(
                        """
                        INSERT INTO outbox (id, type, claimId, payload, state, attempts, lastError, progress,
                                            createdAt, updatedAt)
                        VALUES ('$id', 'PUBLISH_CLAIM', 'claim-1', '{}', '$state', 0, NULL, 0, 1, 1)
                        """.trimIndent(),
                    )
                }

            SkativeDatabase.MIGRATION_38_39.migrate(db)

            db.query("SELECT id, pubkey FROM outbox").use { cursor ->
                assertEquals(1, cursor.count, "only the finished job stays")
                cursor.moveToFirst()
                assertEquals("done", cursor.getString(0))
                assertTrue(cursor.isNull(1), "nobody is recorded as having queued it")
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun `schema 43 adds trick_suggestions and leaves what was there alone`() {
        val (helper, db) = openHelper("suggestions-43.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 42 }
                .forEach { it.migrate(db) }
            db.execSQL(
                """
                INSERT INTO my_reports (id, authorPubkey, targetPubkey, targetEventId, type, note, createdAt, eventId)
                VALUES ('report-1', 'a', 'b', NULL, 'spam', 'n', 1, NULL)
                """.trimIndent(),
            )
            assertTrue("trick_suggestions" !in db.schema().keys, "the table is not there before 43")

            SkativeDatabase.MIGRATION_42_43.migrate(db)

            val shape = db.schema().getValue("trick_suggestions")
            assertEquals(
                setOf(
                    "id", "direction", "ownerPubkey", "otherPubkey", "sport", "trickId", "contextId",
                    "modifierIds", "note", "createdAt", "receivedAt", "state", "landedAt",
                ),
                shape.columns.map { it.substringBefore(' ') }.toSet(),
            )
            db.execSQL(
                """
                INSERT INTO trick_suggestions (id, direction, ownerPubkey, otherPubkey, sport, trickId, contextId,
                                               modifierIds, note, createdAt, receivedAt, state, landedAt)
                VALUES ('s1', 'IN', 'a', 'b', 'skate', 'kickflip', '', '', '', 1, 2, 'NEW', NULL)
                """.trimIndent(),
            )
            db.query("SELECT COUNT(*) FROM my_reports").use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0), "the reports survive")
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun `schema 44 makes every game setter's choice and adds the bags`() {
        val (helper, db) = openHelper("bags-44.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 43 }
                .forEach { it.migrate(db) }
            db.execSQL(
                """
                INSERT INTO games (id, challengerPubkey, opponentPubkey, sport, letters, tries, mode, note,
                                   createdAt, receivedAt, mine, hidden, leftByPubkey)
                VALUES ('game-1', 'a', 'b', 'skate', 'SKATE', 1, 'any', '', 1, 2, 1, 0, NULL)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO game_moves (gameId, claimAddress, moveIndex, riderPubkey, role, mode, sport, trickId,
                                        contextId, modifierIds, label, outcome, capturedAt, createdAt, claimId,
                                        contentHash, vouched)
                VALUES ('game-1', '30580:a:c1', 0, 'a', 'set', 'collection', 'skate', 'kickflip', 'flat', '',
                        'Kickflip', 'landed', NULL, 3, 'c1', NULL, 0)
                """.trimIndent(),
            )
            assertTrue("game_bags" !in db.schema().keys, "the table is not there before 44")

            SkativeDatabase.MIGRATION_43_44.migrate(db)

            db.query("SELECT pick FROM games WHERE id = 'game-1'").use { cursor ->
                cursor.moveToFirst()
                assertEquals("setters-choice", cursor.getString(0))
            }
            db.query("SELECT clipHash FROM game_moves WHERE gameId = 'game-1'").use { cursor ->
                cursor.moveToFirst()
                assertTrue(cursor.isNull(0), "a move from before 44 has no seed yet")
            }
            assertEquals(
                setOf("gameId", "ownerPubkey", "variantsJson", "createdAt", "receivedAt", "beforeFirstMove"),
                db.schema().getValue("game_bags").columns.map { it.substringBefore(' ') }.toSet(),
            )
        } finally {
            helper.close()
        }
    }

    @Test
    fun `schema 45 adds tutorial_links, its tombstones and leaves what was there alone`() {
        val (helper, db) = openHelper("tutorials-45.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 44 }
                .forEach { it.migrate(db) }
            db.execSQL(
                """
                INSERT INTO trick_suggestions (id, direction, ownerPubkey, otherPubkey, sport, trickId, contextId,
                                               modifierIds, note, createdAt, receivedAt, state, landedAt)
                VALUES ('s1', 'IN', 'a', 'b', 'skate', 'kickflip', '', '', '', 1, 2, 'NEW', NULL)
                """.trimIndent(),
            )
            assertTrue("tutorial_links" !in db.schema().keys, "the table is not there before 45")
            assertTrue("tutorial_link_tombstones" !in db.schema().keys, "nor the tombstones")

            SkativeDatabase.MIGRATION_44_45.migrate(db)

            val shape = db.schema().getValue("tutorial_links")
            assertEquals(
                setOf(
                    "id", "ownerPubkey", "fromPubkey", "url", "kind", "title", "sport", "trickId", "contextId",
                    "modifierIds", "shared", "createdAt", "updatedAt",
                ),
                shape.columns.map { it.substringBefore(' ') }.toSet(),
            )
            assertEquals(
                setOf("id", "ownerPubkey", "fromPubkey", "withdrawnAt", "recordedAt"),
                db.schema().getValue("tutorial_link_tombstones").columns.map { it.substringBefore(' ') }.toSet(),
            )
            db.execSQL(
                """
                INSERT INTO tutorial_links (id, ownerPubkey, fromPubkey, url, kind, title, sport, trickId, contextId,
                                            modifierIds, shared, createdAt, updatedAt)
                VALUES ('t1', 'a', '', 'https://www.youtube.com/watch?v=dQw4w9WgXcQ', 'VIDEO', 'Ollie', 'skate',
                        'ollie', 'flat', '', 0, 1, 1)
                """.trimIndent(),
            )
            db.query("SELECT COUNT(*) FROM trick_suggestions").use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0), "the suggestions survive")
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun `schema 46 adds lines and claims lineId, and a claim already here is part of no line`() {
        val (helper, db) = openHelper("lines-46.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 45 }
                .forEach { it.migrate(db) }
            db.execSQL(
                """
                INSERT INTO claims (id, sport, trickId, contextId, modifierIds, variantKey, label, clipId,
                                    sessionId, performedAt, claimedAt, publishedAt, visibility, spotId,
                                    filmedByPubkey, caption, outcome)
                VALUES ('claim-1', 'skate', 'ollie', 'flat', '', 'skate|ollie|flat|', 'Ollie', 'clip-1',
                        'session-1', 1, 2, NULL, 'PRIVATE', NULL, NULL, NULL, 'LANDED')
                """.trimIndent(),
            )
            assertTrue("lines" !in db.schema().keys, "the table is not there before 46")

            SkativeDatabase.MIGRATION_45_46.migrate(db)

            val schema = db.schema()
            assertEquals(
                setOf("id", "sport", "sourceVideoId", "spotId", "sessionId", "createdAt"),
                schema.getValue("lines").columns.map { it.substringBefore(' ') }.toSet(),
            )
            assertEquals(
                setOf(
                    "id", "lineId", "idx", "startMs", "endMs", "trickId", "contextId", "modifierIds", "outcome",
                    "claimId", "clipId", "lastError",
                ),
                schema.getValue("line_segments").columns.map { it.substringBefore(' ') }.toSet(),
            )
            db.query("SELECT lineId, label FROM claims WHERE id = 'claim-1'").use { cursor ->
                assertEquals(1, cursor.count, "the claim survives")
                cursor.moveToFirst()
                assertTrue(cursor.isNull(0), "a claim from before lines is part of no line")
                assertEquals("Ollie", cursor.getString(1))
            }
            // The tables are usable, and the segments cascade on their line.
            db.execSQL("PRAGMA foreign_keys = ON")
            db.execSQL("INSERT INTO lines VALUES ('line-1', 'skate', 'source-1', NULL, 'session-1', 1)")
            db.execSQL(
                "INSERT INTO line_segments VALUES ('seg-1', 'line-1', 0, 0, 1000, 'ollie', 'flat', '', 'LANDED', NULL, NULL, NULL)",
            )
            db.execSQL("DELETE FROM lines WHERE id = 'line-1'")
            db.query("SELECT COUNT(*) FROM line_segments").use { cursor ->
                cursor.moveToFirst()
                assertEquals(0, cursor.getInt(0), "a line's tricks go with it")
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun `schema 47 adds a null rotation to lines and trains`() {
        val (helper, db) = openHelper("rotation-47.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 46 }
                .forEach { it.migrate(db) }
            db.execSQL("INSERT INTO lines VALUES ('line-1', 'skate', 'source-1', NULL, 'session-1', 1)")
            assertTrue("rotation" !in db.schema().getValue("lines").columns.map { it.substringBefore(' ') })

            SkativeDatabase.MIGRATION_46_47.migrate(db)

            val schema = db.schema()
            assertTrue("rotation" in schema.getValue("lines").columns.map { it.substringBefore(' ') })
            assertTrue("rotation" in schema.getValue("trains").columns.map { it.substringBefore(' ') })
            db.query("SELECT sport, rotation FROM lines WHERE id = 'line-1'").use { cursor ->
                assertEquals(1, cursor.count, "the line survives")
                cursor.moveToFirst()
                assertEquals("skate", cursor.getString(0))
                assertTrue(cursor.isNull(1), "a line from before the column has no kept turn")
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun `schema 48 adds the report tables and marks signed public claims`() {
        val (helper, db) = openHelper("reports-48.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 47 }
                .forEach { it.migrate(db) }
            fun remote(id: String, eventId: String?) = db.execSQL(
                "INSERT INTO remote_claims (address, authorPubkey, claimId, eventId, eventJson, sport, trickId, modifierIds, " +
                    "caption, visibility, contentHash, outcome, brandIds, createdAt, receivedAt) VALUES " +
                    "('claim-$id', 'a', '$id', ${eventId?.let { "'$it'" } ?: "NULL"}, '{}', 'skate', 'ollie', '', '', 'public', 'h', 'landed', '', 1, 1)",
            )
            remote("signed", "e1")
            remote("wrapped", null)
            db.execSQL("INSERT INTO my_reports (id, authorPubkey, targetPubkey, type, note, createdAt) VALUES ('r1', 'me', 'them', 'spam', '', 1)")

            SkativeDatabase.MIGRATION_47_48.migrate(db)

            val schema = db.schema()
            assertEquals(
                setOf("id", "owner", "reporterPubkey", "authorPubkey", "itemKey", "nipType", "skativeType", "isPrivate", "withdrawn", "note", "createdAt", "receivedAt"),
                schema.getValue("reports_seen").columns.map { it.substringBefore(' ') }.toSet(),
            )
            assertEquals(setOf("pubkey", "firstSeenAt"), schema.getValue("seen_pubkeys").columns.map { it.substringBefore(' ') }.toSet())
            assertEquals(setOf("owner", "itemKey", "createdAt"), schema.getValue("report_overrides").columns.map { it.substringBefore(' ') }.toSet())
            assertEquals(setOf("owner", "reporterPubkey", "strikes"), schema.getValue("reporter_strikes").columns.map { it.substringBefore(' ') }.toSet())
            assertEquals(
                setOf("index_reports_seen_owner_itemKey(owner,itemKey) unique=0", "index_reports_seen_owner_authorPubkey(owner,authorPubkey) unique=0"),
                schema.getValue("reports_seen").indices,
            )
            for ((table, column) in listOf("claims" to "notForU18", "remote_claims" to "contentWarningU18", "remote_claims" to "arrivedPublic", "public_feed" to "contentWarningU18")) {
                assertTrue(column in schema.getValue(table).columns.map { it.substringBefore(' ') }, "$table.$column")
            }
            // A signed public claim (it has an event id) is marked; a wrapped one is not, and neither is tagged.
            db.query("SELECT address, arrivedPublic, contentWarningU18 FROM remote_claims ORDER BY address").use { cursor ->
                assertEquals(2, cursor.count)
                val rows = mutableMapOf<String, Pair<Int, Int>>()
                cursor.moveToPosition(-1)
                while (cursor.moveToNext()) rows[cursor.getString(0)] = cursor.getInt(1) to cursor.getInt(2)
                assertEquals(1 to 0, rows["claim-signed"])
                assertEquals(0 to 0, rows["claim-wrapped"])
            }
            // A report already made was public: not private, no address, no second look.
            db.query("SELECT type, targetAddress, skativeType, isPrivate, secondLookAt FROM my_reports WHERE id = 'r1'").use { cursor ->
                cursor.moveToFirst()
                assertEquals("spam", cursor.getString(0))
                assertTrue(cursor.isNull(1) && cursor.isNull(2) && cursor.isNull(4))
                assertEquals(0, cursor.getInt(3))
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun `schema 49 adds the tutorial video tables and leaves saved links alone`() {
        val (helper, db) = openHelper("tutorial-videos-49.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS
                .sortedBy { it.startVersion }
                .filter { it.endVersion <= 48 }
                .forEach { it.migrate(db) }
            db.execSQL(
                """
                INSERT INTO tutorial_links (id, ownerPubkey, fromPubkey, url, kind, title, sport, trickId, contextId,
                                            modifierIds, shared, createdAt, updatedAt)
                VALUES ('t1', 'a', '', 'https://www.youtube.com/watch?v=dQw4w9WgXcQ', 'VIDEO', 'Ollie', 'skate',
                        'ollie', 'flat', '', 0, 1, 1)
                """.trimIndent(),
            )
            for (table in listOf("tutorial_videos", "tutorial_video_tombstones", "tutorial_marks")) {
                assertTrue(table !in db.schema().keys, "$table is not there before 49")
            }

            SkativeDatabase.MIGRATION_48_49.migrate(db)

            val schema = db.schema()
            assertEquals(
                setOf(
                    "id", "ownerPubkey", "fromPubkey", "title", "sport", "trickId", "contextId", "modifierIds", "filePath",
                    "durationMs", "width", "height", "blobHash", "blobUrl", "contentKey", "blobServer", "shared", "notForU18",
                    "createdAt", "updatedAt", "workedAt",
                ),
                schema.getValue("tutorial_videos").columns.map { it.substringBefore(' ') }.toSet(),
            )
            assertEquals(
                setOf("index_tutorial_videos_ownerPubkey_sport_trickId(ownerPubkey,sport,trickId) unique=0"),
                schema.getValue("tutorial_videos").indices,
            )
            assertEquals(
                setOf("id", "ownerPubkey", "fromPubkey", "withdrawnAt", "recordedAt"),
                schema.getValue("tutorial_video_tombstones").columns.map { it.substringBefore(' ') }.toSet(),
            )
            assertEquals(
                setOf("ownerPubkey", "tutorialId", "fromPubkey", "at", "withdrawn"),
                schema.getValue("tutorial_marks").columns.map { it.substringBefore(' ') }.toSet(),
            )
            // The optional columns are really optional, and the marks are keyed one per rider per tutorial.
            db.execSQL(
                "INSERT INTO tutorial_videos (id, ownerPubkey, fromPubkey, title, sport, trickId, modifierIds, durationMs, " +
                    "shared, notForU18, createdAt, updatedAt) VALUES ('v1', 'a', '', 'Ollie', 'skate', 'ollie', '', 60000, 0, 0, 1, 1)",
            )
            db.query("SELECT contextId, filePath, blobHash, blobServer, workedAt FROM tutorial_videos WHERE id = 'v1'").use { cursor ->
                cursor.moveToFirst()
                assertTrue((0..4).all { cursor.isNull(it) })
            }
            db.execSQL("INSERT INTO tutorial_marks VALUES ('a', 'v1', 'b', 5, 0)")
            val duplicate = runCatching { db.execSQL("INSERT INTO tutorial_marks VALUES ('a', 'v1', 'b', 6, 1)") }
            assertTrue(duplicate.isFailure, "a rider marks a tutorial once")
            db.query("SELECT COUNT(*) FROM tutorial_links").use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0), "the saved links survive")
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun `49 to 50 adds bounded remote withdrawal storage and preserves claims`() {
        val (helper, db) = openHelper("withdrawals-50.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS.filter { it.endVersion <= 49 }.forEach { it.migrate(db) }
            val before = db.schema()
            SkativeDatabase.MIGRATION_49_50.migrate(db)
            SkativeDatabase.MIGRATION_49_50.migrate(db) // additive and idempotent
            assertEquals(before.keys + "remote_withdrawals", db.schema().keys)
            assertEquals(setOf("owner", "address", "withdrawnAt", "recordedAt"),
                db.schema().getValue("remote_withdrawals").columns.map { it.substringBefore(' ') }.toSet())
            db.execSQL("INSERT INTO remote_withdrawals VALUES ('a', '30580:a:clip', 5, 6)")
            assertTrue(runCatching { db.execSQL("INSERT INTO remote_withdrawals VALUES ('a', '30580:a:clip', 7, 8)") }.isFailure)
            db.execSQL("INSERT INTO remote_withdrawals VALUES ('b', '30580:a:clip', 7, 8)")
        } finally { helper.close() }
    }

    @Test
    fun `50 to 51 defaults old claims off and preserves withdrawals`() {
        val (helper, db) = openHelper("notes-51.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS.filter { it.endVersion <= 50 }.forEach { it.migrate(db) }
            db.execSQL("INSERT INTO claims (id, sport, trickId, contextId, modifierIds, variantKey, label, clipId, sessionId, performedAt, claimedAt, visibility, outcome) VALUES ('c', 'skate', 'ollie', 'flat', '', 'ollie', 'Ollie', 'clip', 'session', 1, 2, 'PUBLIC', 'LANDED')")
            db.execSQL("INSERT INTO remote_withdrawals VALUES ('a', '30580:a:c', 5, 6)")
            SkativeDatabase.MIGRATION_50_51.migrate(db)
            db.query("SELECT postToNostrFeed, noteEventId, label FROM claims WHERE id = 'c'").use {
                assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)); assertTrue(it.isNull(1)); assertEquals("Ollie", it.getString(2))
            }
            db.query("SELECT withdrawnAt FROM remote_withdrawals").use { assertTrue(it.moveToFirst()); assertEquals(5, it.getInt(0)) }
        } finally { helper.close() }
    }

    @Test
    fun `51 to 52 adds saved and remote parts preserving claims and withdrawals`() {
        val (helper, db) = openHelper("parts-52.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS.filter { it.endVersion <= 51 }.forEach { it.migrate(db) }
            db.execSQL("INSERT INTO claims (id, sport, trickId, contextId, modifierIds, variantKey, label, clipId, sessionId, performedAt, claimedAt, visibility, outcome) VALUES ('c', 'skate', 'ollie', 'flat', '', 'ollie', 'Ollie', 'clip', 'session', 1, 2, 'PRIVATE', 'LANDED')")
            db.execSQL("INSERT INTO remote_withdrawals VALUES ('a', '30580:a:c', 5, 6)")
            val before = db.schema()
            SkativeDatabase.MIGRATION_51_52.migrate(db)
            assertEquals(before.keys + setOf("parts", "remote_parts"), db.schema().keys)
            assertTrue("partChapters" in db.schema().getValue("public_feed").columns.map { it.substringBefore(' ') })
            assertTrue("renderSha256" in db.schema().getValue("parts").columns.map { it.substringBefore(' ') })
            db.query("SELECT label, visibility FROM claims WHERE id = 'c'").use {
                assertTrue(it.moveToFirst()); assertEquals("Ollie", it.getString(0)); assertEquals("PRIVATE", it.getString(1))
            }
            db.query("SELECT withdrawnAt FROM remote_withdrawals").use { assertTrue(it.moveToFirst()); assertEquals(5, it.getInt(0)) }
        } finally { helper.close() }
    }

    @Test
    fun `52 to 53 adds tombstones and leaves one vouch per voucher per claim`() {
        val (helper, db) = openHelper("tombstones-53.db")
        try {
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS.filter { it.endVersion <= 52 }.forEach { it.migrate(db) }
            fun vouch(id: String, voucher: String, claimant: String, at: Int) = db.execSQL(
                "INSERT INTO vouches (id, claimAddress, voucherPubkey, claimantPubkey, claimContentHash, method, clean, comment, createdAt, eventJson) " +
                    "VALUES ('$id', '30580:c:x', '$voucher', '$claimant', 'h', 'witnessed-in-person', 0, '', $at, NULL)",
            )
            vouch("old", "v", "c", 1)
            vouch("new", "V", "c", 2)
            vouch("other", "w", "c", 1)
            vouch("self", "c", "c", 3)
            val before = db.schema()
            SkativeDatabase.MIGRATION_52_53.migrate(db)
            assertEquals(before.keys + setOf("replaceable_tombstones"), db.schema().keys)
            val ids = mutableListOf<String>()
            db.query("SELECT id FROM vouches ORDER BY id").use { while (it.moveToNext()) ids += it.getString(0) }
            assertEquals(listOf("new", "other"), ids)
        } finally { helper.close() }
    }

    @Test
    fun `53 to 54 fixes each claim's performed date, gives game moves their own blob columns, and records blob servers, pending events, Friends recipients and deleted claims`() {
        val (helper, db) = openHelper("performed-54.db")
        val zone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/London"))
            createVersionOne(db)
            SkativeDatabase.MIGRATIONS.filter { it.endVersion <= 53 }.forEach { it.migrate(db) }
            // 23:30 on 1 July 2026 in London is already 2 July in UTC.
            val lateEvening = java.time.ZonedDateTime.of(2026, 7, 1, 23, 30, 0, 0, java.time.ZoneId.of("Europe/London"))
                .toInstant().toEpochMilli()
            db.execSQL("INSERT INTO claims (id, sport, trickId, contextId, modifierIds, variantKey, label, clipId, sessionId, performedAt, claimedAt, visibility, outcome) VALUES ('c', 'skate', 'ollie', 'flat', '', 'ollie', 'Ollie', 'clip', 'session', $lateEvening, 2, 'PUBLIC', 'LANDED')")
            SkativeDatabase.MIGRATION_53_54.migrate(db)
            db.query("SELECT performedDate, label FROM claims WHERE id = 'c'").use {
                assertTrue(it.moveToFirst()); assertEquals("2026-07-01", it.getString(0)); assertEquals("Ollie", it.getString(1))
            }
            val moves = db.schema().getValue("game_moves").columns.map { it.substringBefore(' ') }
            listOf("blobSha256", "blobUrl", "stickerUrl", "contentKeyHex", "publishedClipSha256").forEach {
                assertTrue(it in moves, "game_moves has no $it")
            }
            // Review 0.5.2, M8 and M7: each blob's upload server, and the
            // signed Public events kept until a relay acknowledges them.
            fun columns(table: String) = db.schema().getValue(table).columns.map { it.substringBefore(' ') }
            mapOf(
                // M9: who a Friends share went to.
                "claims" to listOf("blobServer", "stickerServer", "videoEventJson", "noteEventJson", "sharedWith"),
                "trains" to listOf("blobServer", "stickerServer", "videoEventJson", "sharedWith"),
                "game_moves" to listOf("blobServer", "stickerServer"),
            ).forEach { (table, added) ->
                added.forEach { assertTrue(it in columns(table), "$table has no $it") }
            }
            // Claims the rider deleted, which a merge restore skips.
            assertEquals(setOf("claimId", "deletedAt"), columns("deleted_claims").toSet())
            db.query("SELECT blobServer, videoEventJson, sharedWith FROM claims WHERE id = 'c'").use {
                assertTrue(it.moveToFirst()); assertTrue(it.isNull(0)); assertTrue(it.isNull(1)); assertTrue(it.isNull(2))
            }
        } finally {
            java.util.TimeZone.setDefault(zone)
            helper.close()
        }
    }

    // ---- the two databases being compared ---------------------------------

    private fun migratedFromVersionOne(): Map<String, TableShape> {
        val (helper, db) = openHelper("migrated.db")
        return try {
            createVersionOne(db)
            runMigrations(db)
            db.schema()
        } finally {
            helper.close()
        }
    }

    private fun freshlyCreated(): Map<String, TableShape> {
        val room = Room.databaseBuilder(context, SkativeDatabase::class.java, "fresh.db")
            .addMigrations(*SkativeDatabase.MIGRATIONS.toTypedArray())
            .build()
        return try {
            room.openHelper.writableDatabase.schema()
        } finally {
            room.close()
        }
    }

    private fun runMigrations(db: SupportSQLiteDatabase) {
        SkativeDatabase.MIGRATIONS.sortedBy { it.startVersion }.forEach { it.migrate(db) }
    }

    private fun openHelper(name: String): Pair<SupportSQLiteOpenHelper, SupportSQLiteDatabase> {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build(),
        )
        return helper to helper.writableDatabase
    }

    // ---- version 1, as it shipped ----------------------------------------

    /**
     * The five tables of version 1, written out by hand.
     *
     * Transcribed from `Entities.kt` at commit b65b8c1 -- the last commit
     * before the first migration -- in the form Room itself generates:
     * back-quoted names, `INTEGER`/`TEXT`/`REAL`, `NOT NULL` where the Kotlin
     * type is not nullable. There is no other copy of version 1 anywhere: it
     * shipped before `exportSchema` was turned on, so this is it.
     */
    private fun createVersionOne(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `source_videos` (
                `id` TEXT NOT NULL, `sha256` TEXT NOT NULL, `capturedAt` INTEGER,
                `durationMs` INTEGER NOT NULL, `width` INTEGER NOT NULL, `height` INTEGER NOT NULL,
                `deviceMake` TEXT, `deviceModel` TEXT, `contentUri` TEXT,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_source_videos_sha256` ON `source_videos` (`sha256`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `clips` (
                `id` TEXT NOT NULL, `sourceVideoId` TEXT NOT NULL, `trimStartMs` INTEGER NOT NULL,
                `trimEndMs` INTEGER NOT NULL, `filePath` TEXT NOT NULL, `thumbnailPath` TEXT NOT NULL,
                `stickerFrameMs` INTEGER NOT NULL, `stickerCropX` REAL NOT NULL, `stickerCropY` REAL NOT NULL,
                `stickerCropSize` REAL NOT NULL, `sha256` TEXT NOT NULL, `createdAt` INTEGER NOT NULL,
                PRIMARY KEY(`id`),
                FOREIGN KEY(`sourceVideoId`) REFERENCES `source_videos`(`id`)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_clips_sourceVideoId` ON `clips` (`sourceVideoId`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `sessions` (
                `id` TEXT NOT NULL, `date` TEXT NOT NULL, `spotId` TEXT, `spotName` TEXT,
                `createdAt` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_sessions_date` ON `sessions` (`date`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `spots` (
                `id` TEXT NOT NULL, `name` TEXT NOT NULL, `geohash` TEXT, `precision` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_spots_name` ON `spots` (`name`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `claims` (
                `id` TEXT NOT NULL, `sport` TEXT NOT NULL, `trickId` TEXT NOT NULL,
                `contextId` TEXT NOT NULL, `modifierIds` TEXT NOT NULL, `variantKey` TEXT NOT NULL,
                `label` TEXT NOT NULL, `clipId` TEXT NOT NULL, `sessionId` TEXT NOT NULL,
                `performedAt` INTEGER NOT NULL, `claimedAt` INTEGER NOT NULL, `publishedAt` INTEGER,
                `visibility` TEXT NOT NULL, `spotId` TEXT, `filmedByPubkey` TEXT, `caption` TEXT,
                `outcome` TEXT NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_claims_sport` ON `claims` (`sport`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_claims_variantKey` ON `claims` (`variantKey`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_claims_clipId` ON `claims` (`clipId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_claims_sessionId` ON `claims` (`sessionId`)")
    }

    // ---- reading a schema back -------------------------------------------

    private data class TableShape(val columns: Set<String>, val indices: Set<String>)

    /** Room's own bookkeeping, and SQLite's: neither is part of what a migration owes. */
    private val ignored = setOf("android_metadata", "room_master_table", "sqlite_sequence")

    private fun SupportSQLiteDatabase.schema(): Map<String, TableShape> {
        val tables = mutableListOf<String>()
        query("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name").use { cursor ->
            while (cursor.moveToNext()) cursor.getString(0).takeIf { it !in ignored }?.let(tables::add)
        }
        return tables.associateWith { table -> TableShape(columnsOf(table), indicesOf(table)) }
    }

    private fun SupportSQLiteDatabase.columnsOf(table: String): Set<String> {
        val columns = mutableSetOf<String>()
        query("PRAGMA table_info(`$table`)").use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(cursor.getColumnIndexOrThrow("name"))
                val type = cursor.getString(cursor.getColumnIndexOrThrow("type"))
                val notNull = cursor.getInt(cursor.getColumnIndexOrThrow("notnull"))
                val primaryKey = cursor.getInt(cursor.getColumnIndexOrThrow("pk"))
                columns += "$name $type notNull=$notNull pk=$primaryKey"
            }
        }
        return columns
    }

    private fun SupportSQLiteDatabase.indicesOf(table: String): Set<String> {
        val indices = mutableSetOf<String>()
        query("PRAGMA index_list(`$table`)").use { list ->
            while (list.moveToNext()) {
                val name = list.getString(list.getColumnIndexOrThrow("name"))
                // A primary key or a UNIQUE constraint makes SQLite mint its
                // own index; the table definition already carries that fact.
                if (name.startsWith("sqlite_autoindex_")) continue
                val unique = list.getInt(list.getColumnIndexOrThrow("unique"))
                val columns = mutableListOf<String>()
                query("PRAGMA index_info(`$name`)").use { info ->
                    while (info.moveToNext()) columns += info.getString(info.getColumnIndexOrThrow("name"))
                }
                indices += "$name(${columns.joinToString(",")}) unique=$unique"
            }
        }
        return indices
    }
}
