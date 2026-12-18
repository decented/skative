package dev.forgesworn.skative.rehearsal

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import dev.forgesworn.skative.data.FeedPreferences
import dev.forgesworn.skative.data.PartSourceChapter
import dev.forgesworn.skative.data.RiderStorage
import dev.forgesworn.skative.data.db.*
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.protocol.BlossomAuth
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Avoid starting the app's networking or signer during an offline rehearsal. */
class OfflineRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application =
        super.newApplication(cl, Application::class.java.name, context)
}

/** Also compiled against each historical build, so each version writes its own Room rows. */
internal class RiderFixture(letter: Char) {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    init {
        assumeTrue(context.packageName == "dev.forgesworn.skative.rehearsal")
    }

    val owner = letter.toString().repeat(64)
    private val storage = RiderStorage(context, owner)
    val media = MediaStorage(storage)
    val video = File(context.filesDir, "fixture-$letter.mp4")
    val archive = File(context.filesDir, "transfer.zip")
    private val prefs = FeedPreferences(storage)
    private val clip = media.clipFile("same")
    private val thumb = media.thumbFile("same")
    private val sticker = media.stickerFile("same")
    private val part = media.partFile("part")
    private val take = media.takeFile("unsorted")
    private val stamp = 1_700_000_000L

    suspend fun <T> withDb(block: suspend (SkativeDatabase) -> T): T {
        val db = SkativeDatabase.build(context, storage.databaseName)
        return try { block(db) } finally { db.close() }
    }

    private fun hash(file: File) = file.inputStream().use { BlossomAuth.sha256(it) }

    private fun frame(file: File): Bitmap {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            checkNotNull(retriever.getFrameAtTime(500_000, MediaMetadataRetriever.OPTION_CLOSEST))
        } finally { retriever.release() }
    }

    suspend fun seed() = withDb { db ->
        check(db.claimDao().all().isEmpty())
        val digest = hash(video)
        for (out in listOf(clip, part, take)) video.copyTo(out)
        val bitmap = frame(clip)
        for (out in listOf(thumb, sticker)) out.outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it))
        }
        bitmap.recycle()
        val source = SourceVideoEntity("source", digest, stamp, 1000, 320, 240, null, null, null)
        db.sourceVideoDao().upsert(source)
        db.sourceVideoDao().upsert(source.copy(id = "unsorted", quickKeepRoll = "roll", contentUri = take.toURI().toString()))
        db.clipDao().upsert(ClipEntity("same", "source", 0, 1000, clip.path, thumb.path, 500, 0f, 0f, 1f, digest, stamp))
        db.sessionDao().upsert(SessionEntity("session", "2023-11-14", null, null, stamp))
        db.claimDao().upsert(ClaimEntity(
            "claim", "skate", "ollie", "flat", "", "skate|ollie|flat|", "Ollie", "same", "session",
            stamp, stamp, null, "PRIVATE", null, null, owner, "LANDED",
        ))
        val chapters = Json.encodeToString(listOf(PartSourceChapter("claim", 0, 1000, "Ollie", "skate", "ollie")))
        db.partDao().upsert(PartEntity("part", owner, "Fixture", "skate", part.path, null,
            1000, 320, 240, chapters, digest, false, false, "PRIVATE", stamp))
        prefs.setMutedPubkeys(setOf(owner))
    }

    suspend fun verify(upgraded: Boolean) = withDb { db ->
        if (upgraded) check(prefs.mutedPubkeys.first() == setOf(owner))
        val claim = db.claimDao().all().single()
        check(claim.caption == owner && claim.visibility == "PRIVATE")
        check(claim.sessionId == db.sessionDao().all().single().id)
        val saved = db.clipDao().all().single()
        check(saved.filePath == clip.path && saved.thumbnailPath == thumb.path)
        check(thumb.length() > 0 && hash(sticker) == hash(thumb))
        val render = db.partDao().all().single()
        check(render.ownerPubkey == owner && render.filePath == part.path && render.visibility == "PRIVATE")
        val unsorted = db.sourceVideoDao().all().single { it.id == "unsorted" }
        check(unsorted.quickKeepRoll == "roll" && unsorted.contentUri == take.toURI().toString())
        val expected = hash(video)
        check(saved.sha256 == expected)
        for (out in listOf(clip, part, take)) {
            check(hash(out) == expected)
            frame(out).recycle()
        }
        check(db.outboxDao().runnable().isEmpty())
    }
}

class RiderFixtureTest {
    @Test fun seedTwoRiders() = runBlocking<Unit> {
        for (letter in "ab") RiderFixture(letter).seed()
    }

    @Test fun verifyTwoRiders() = runBlocking<Unit> {
        for (letter in "ab") RiderFixture(letter).verify(upgraded = true)
    }
}
