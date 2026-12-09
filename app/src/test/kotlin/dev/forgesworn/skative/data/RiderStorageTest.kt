package dev.forgesworn.skative.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.SourceVideoEntity
import dev.forgesworn.skative.data.db.TrickGoalEntity
import dev.forgesworn.skative.data.export.ScrapbookImporter
import dev.forgesworn.skative.data.export.ScrapbookZip
import dev.forgesworn.skative.data.export.SharedScrapbookArchive
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.protocol.KeyGen
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RiderStorageTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Test fun `switching riders replaces the scrapbook media preferences and signer together`() = runBlocking<Unit> {
        val alice = KeyGen.randomSigner()
        val bob = KeyGen.randomSigner()
        val guest = SkativeContainer.get(app)
        guest.loginGate.runGated("photo", 42, "spot/park")
        SkativeContainer.paired(alice, "bunker://alice", alice.pubkeyHex, null)
        val first = SkativeContainer.get(app)
        assertEquals("spot/park", first.loginNavigation.pending.value?.route)
        var resumed: Any? = null
        first.loginGate.registerAction("photo") { resumed = it }
        assertTrue(first.loginGate.resumePending(true))
        assertEquals(42, resumed)
        val goal = TrickGoalEntity("same-id", "skate", "ollie", "flat", 1)
        first.database.trickGoalDao().upsert(goal)
        first.mediaStorage.clipFile("same-id").writeText("Alice")
        first.feedPreferences.setMutedPubkeys(setOf(bob.pubkeyHex))
        first.identity.setProfile("Alice", null)

        SkativeContainer.logOut(first)
        val loggedOut = SkativeContainer.get(app)
        assertNull(loggedOut.signers.activePubkey.value)
        assertNull(loggedOut.identity.profile.value.displayName)
        assertTrue(loggedOut.database.trickGoalDao().all().isEmpty())
        assertFalse(loggedOut.mediaStorage.clipFile("same-id").exists())

        SkativeContainer.paired(bob, "bunker://bob", bob.pubkeyHex, null)
        val second = SkativeContainer.get(app)
        assertEquals(bob.pubkeyHex, second.signers.requireSigner().pubkeyHex)
        assertFalse(first.signers.loggedIn)
        assertTrue(second.database.trickGoalDao().all().isEmpty())
        assertTrue(second.feedPreferences.mutedPubkeys.first().isEmpty())
        assertFalse(second.mediaStorage.clipFile("same-id").exists())
        second.mediaStorage.clipFile("same-id").writeText("Bob")
        SkativeContainer.logOut(first)
        assertSame(second, SkativeContainer.get(app))

        SkativeContainer.paired(alice, "bunker://alice", alice.pubkeyHex, null)
        val returned = SkativeContainer.get(app)
        assertEquals(listOf(goal), returned.database.trickGoalDao().all())
        assertEquals("Alice", returned.mediaStorage.clipFile("same-id").readText())
        assertEquals("Alice", returned.identity.profile.value.displayName)
        assertEquals(setOf(bob.pubkeyHex), returned.feedPreferences.mutedPubkeys.first())
        assertFalse(second.signers.loggedIn)
    }

    @Test fun `the older shared database is recovered only on an explicit claim or export`() = runBlocking<Unit> {
        val alice = "a".repeat(64)
        val bob = "b".repeat(64)
        val aliceStorage = RiderStorage(app, alice)
        val goal = TrickGoalEntity("old", "skate", "kickflip", "flat", 1)
        val legacy = SkativeDatabase.build(app)
        val take = MediaStorage(app).takeFile("old-take").apply { writeText("untrimmed original") }
        val hash = take.inputStream().use { dev.forgesworn.skative.protocol.BlossomAuth.sha256(it) }
        try {
            legacy.trickGoalDao().upsert(goal)
            legacy.sourceVideoDao().upsert(SourceVideoEntity("old-take", hash, 1, 1000, 100, 100,
                null, null, take.toURI().toString(), quickKeepRoll = "sunday"))
        } finally { legacy.close() }
        val archive = SharedScrapbookArchive(app)
        val personal = SkativeDatabase.build(app, aliceStorage.databaseName)
        try {
            assertTrue(personal.trickGoalDao().all().isEmpty())
            val bytes = ByteArrayOutputStream()
            archive.export(bob, bytes)
            val manifest = ScrapbookZip.read(bytes.toByteArray().inputStream(), destinationFor = { null })
            assertEquals("old", manifest.goals.single().id)
            assertTrue(personal.trickGoalDao().all().isEmpty())
            val importer = ScrapbookImporter(personal, MediaStorage(aliceStorage))
            assertEquals(1, archive.claim(alice, aliceStorage.cacheDir, importer).goals)
            // A finished claim is not offered again: a second merge would revive what the rider deleted since.
            assertFalse(archive.claimableBy(alice))
            assertFailsWith<IllegalStateException> { archive.claim(alice, aliceStorage.cacheDir, importer) }
            assertEquals(listOf(goal), personal.trickGoalDao().all())
            val recovered = assertNotNull(personal.sourceVideoDao().byId("old-take"))
            val riderTake = MediaStorage(aliceStorage).takeFile("old-take")
            assertEquals("sunday", recovered.quickKeepRoll)
            assertEquals(riderTake.toURI().toString(), recovered.contentUri)
            assertEquals("untrimmed original", riderTake.readText())
            assertTrue(take.isFile)
            assertFalse(archive.availableTo(bob))
            assertFailsWith<IllegalStateException> { archive.export(bob, ByteArrayOutputStream()) }
            assertTrue(archive.availableTo(alice))
        } finally { personal.close() }
    }
}
