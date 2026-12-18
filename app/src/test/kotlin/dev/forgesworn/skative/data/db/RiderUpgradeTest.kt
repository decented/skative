package dev.forgesworn.skative.data.db

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.data.FeedPreferences
import dev.forgesworn.skative.data.RiderStorage
import dev.forgesworn.skative.media.MediaStorage
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Exercise Room's actual on-disk upgrade and identity check, including the no-migration case. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RiderUpgradeTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Test fun `0_5_2 riders upgrade independently from schema 52`() = exerciseUpgrade(52)

    @Test fun `0_5_3 riders keep their schema 54 data on reopen`() = exerciseUpgrade(54)

    private fun exerciseUpgrade(version: Int) = runBlocking<Unit> {
        val riders = listOf("a".repeat(64), "b".repeat(64))
        // Both riders deliberately use identical local IDs and filenames.
        for (owner in riders) {
            val media = MediaStorage(RiderStorage(app, owner))
            media.clipFile("clip").writeText("video-$owner")
            media.thumbFile("clip").writeText("thumb-$owner")
            FeedPreferences(RiderStorage(app, owner)).setMutedPubkeys(setOf(riders.single { it != owner }))
            app.openOrCreateDatabase("skative-$owner.db", Context.MODE_PRIVATE, null).use { db ->
                createReleasedSchema(db, version)
                seedScrapbook(db, owner, media, version)
            }
        }

        // Reopening the first after the second also checks that the migrated file is durable.
        for (owner in riders + riders.first()) {
            val storage = RiderStorage(app, owner)
            storage.adoptLegacyPreferences()
            assertEquals(setOf(riders.single { it != owner }), FeedPreferences(storage).mutedPubkeys.first())
            val db = SkativeDatabase.build(app, storage.databaseName)
            try {
                val claim = db.claimDao().all().single()
                assertEquals(owner, claim.caption)
                assertEquals("PRIVATE", claim.visibility)
                assertEquals(if (version == 52) SessionGrouper.localDate(1) else "1969-12-31", claim.performedDate)
                val joined = assertNotNull(db.claimDao().byId(claim.id))
                assertEquals("session", joined.session?.id)
                val clip = assertNotNull(joined.clip)
                assertEquals(owner, clip.source?.sha256)
                assertEquals("video-$owner", File(clip.clip.filePath).readText())
                assertEquals("thumb-$owner", File(clip.clip.thumbnailPath).readText())
                assertEquals("latest-$owner", db.vouchDao().all().single().id)
                assertEquals(if (version == 52) emptyList() else listOf(owner), db.deletedClaimDao().ids())
            } finally {
                db.close()
            }
        }
    }

    // Use the committed release schemas, independently of the migration SQL under test.
    private fun createReleasedSchema(db: SQLiteDatabase, version: Int) {
        val file = File("schemas/${SkativeDatabase::class.java.name}/$version.json")
        val schema = JSONObject(file.readText()).getJSONObject("database")
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            fun create(spec: JSONObject) {
                db.execSQL(spec.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName")))
            }
            create(entity)
            val indices = entity.optJSONArray("indices") ?: continue
            for (j in 0 until indices.length()) create(indices.getJSONObject(j))
        }
        val setup = schema.getJSONArray("setupQueries")
        for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
        db.version = schema.getInt("version")
    }

    private fun seedScrapbook(db: SQLiteDatabase, owner: String, media: MediaStorage, version: Int) {
        db.execSQL(
            """INSERT INTO source_videos (id, sha256, durationMs, width, height, origin)
                VALUES ('source', ?, 1000, 640, 480, 'import')""",
            arrayOf(owner),
        )
        db.execSQL(
            """INSERT INTO clips (id, sourceVideoId, trimStartMs, trimEndMs, filePath, thumbnailPath,
                stickerFrameMs, stickerCropX, stickerCropY, stickerCropSize, sha256, createdAt)
                VALUES ('clip', 'source', 0, 1000, ?, ?, 500, 0, 0, 1, ?, 1)""",
            arrayOf(media.clipFile("clip").path, media.thumbFile("clip").path, owner),
        )
        db.execSQL("INSERT INTO sessions (id, date, createdAt) VALUES ('session', '1969-12-31', 1)")
        db.execSQL(
            """INSERT INTO claims (id, sport, trickId, contextId, modifierIds, variantKey, label, clipId,
                sessionId, performedAt, claimedAt, visibility, caption, outcome, showSpotPublicly, notForU18, brandIds)
                VALUES ('claim', 'skate', 'ollie', 'flat', '', 'skate|ollie|flat|', 'Ollie', 'clip',
                'session', 1, 2, 'PRIVATE', ?, 'LANDED', 0, 0, '')""",
            arrayOf(owner),
        )
        fun vouch(id: String, at: Int) = db.execSQL(
            """INSERT INTO vouches (id, claimAddress, voucherPubkey, claimantPubkey, claimContentHash,
                method, clean, comment, createdAt)
                VALUES (?, ?, 'voucher', ?, 'hash', 'witnessed-in-person', 0, '', ?)""",
            arrayOf<Any>("$id-$owner", "30580:$owner:claim", owner, at),
        )
        if (version == 52) {
            vouch("old", 1)
        } else {
            db.execSQL("UPDATE claims SET performedDate = '1969-12-31'")
            db.execSQL("INSERT INTO deleted_claims VALUES (?, 1)", arrayOf(owner))
        }
        vouch("latest", 2)
    }
}
