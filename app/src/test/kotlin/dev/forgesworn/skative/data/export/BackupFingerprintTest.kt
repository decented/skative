package dev.forgesworn.skative.data.export

import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.db.ClaimEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.media.MediaStorage
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * [BackupFingerprint]'s stand-in for "has anything the export writes
 * changed" (decisions-v0.2 §35 session 4, decision 2; review round 1,
 * P1-1/P1-2), against a real (in-memory) database.
 */
class BackupFingerprintTest : RoomTest() {

    private val mediaStorage by lazy { MediaStorage(ApplicationProvider.getApplicationContext()) }
    private val exporter by lazy { ScrapbookExporter(db, mediaStorage) }

    private fun claim(id: String, caption: String?) = ClaimEntity(
        id = id,
        sport = "skate",
        trickId = "kickflip",
        contextId = "flat",
        modifierIds = "",
        variantKey = "skate|kickflip|flat|",
        label = "Kickflip",
        clipId = "clip-1",
        sessionId = "session-1",
        performedAt = 1,
        claimedAt = 1,
        publishedAt = null,
        visibility = "PRIVATE",
        spotId = null,
        filmedByPubkey = null,
        caption = caption,
        outcome = "LANDED",
    )

    private suspend fun fingerprint(
        enabledSports: Set<String> = setOf("skate"),
        folderId: String = "folder-1",
        includeIdentity: Boolean = false,
    ) = BackupFingerprint.compute(
        exporter.buildManifest(enabledSports, System.currentTimeMillis()),
        folderId,
        if (includeIdentity) BackupIdentity("a".repeat(64)) else null,
    )

    @Test
    fun `an empty database has a stable fingerprint`() = runTest {
        assertEquals(fingerprint(), fingerprint())
    }

    @Test
    fun `adding a row changes the fingerprint`() = runTest {
        val before = fingerprint()

        db.claimDao().upsert(claim("claim-1", caption = "first go"))

        assertNotEquals(before, fingerprint())
    }

    @Test
    fun `two reads with nothing written in between agree`() = runTest {
        db.claimDao().upsert(claim("claim-1", caption = "first go"))

        assertEquals(fingerprint(), fingerprint())
    }

    @Test
    fun `a note edit changes it though the row count does not`() = runTest {
        db.claimDao().upsert(claim("claim-1", caption = "first go"))
        val before = fingerprint()

        db.claimDao().upsert(claim("claim-1", caption = "landed clean this time"))

        assertNotEquals(before, fingerprint())
    }

    @Test
    fun `a folder change alone changes it`() = runTest {
        db.claimDao().upsert(claim("claim-1", caption = "first go"))

        assertNotEquals(fingerprint(folderId = "folder-1"), fingerprint(folderId = "folder-2"))
    }

    @Test
    fun `an identity toggle alone changes it`() = runTest {
        db.claimDao().upsert(claim("claim-1", caption = "first go"))

        assertNotEquals(fingerprint(includeIdentity = false), fingerprint(includeIdentity = true))
    }

    @Test
    fun `sports iteration order does not trigger a fresh backup`() = runTest {
        assertEquals(fingerprint(setOf("bmx", "skate")), fingerprint(setOf("skate", "bmx")))
    }

    @Test
    fun `an enabled-sports change alone changes it`() = runTest {
        assertNotEquals(
            fingerprint(enabledSports = setOf("skate")),
            fingerprint(enabledSports = setOf("skate", "bmx")),
        )
    }
}
