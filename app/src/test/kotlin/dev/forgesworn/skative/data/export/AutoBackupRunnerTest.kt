package dev.forgesworn.skative.data.export

import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.db.ClaimEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.media.MediaStorage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

/**
 * [AutoBackupRunner]'s success, skip and failure paths (decisions-v0.2 §35
 * session 4; review round 1), against a real (in-memory) database and a fake
 * [BackupTarget] -- no WorkManager, no SAF and no device involved, matching
 * how [dev.forgesworn.skative.data.db.RoomTest] already lets a DAO test avoid
 * all three.
 */
class AutoBackupRunnerTest : RoomTest() {

    private val mediaStorage by lazy { MediaStorage(ApplicationProvider.getApplicationContext()) }
    private val runner by lazy { AutoBackupRunner(db, mediaStorage) }

    /**
     * In-memory stand-in for a SAF folder: a name-keyed map, with each write
     * timestamped in write order, and [write]/[read]/[rename] behaving the
     * way [SafFolderTarget] does -- a `.part.zip` reopens as exactly the
     * bytes that were written, and a rename moves the entry rather than
     * copying it.
     *
     * [rename] on create: when true, mimics the real bug a document provider
     * can introduce -- a name it is asked to create or rename to that does
     * not already end `.zip` comes back renamed with `.zip` appended, the
     * exact behaviour that made `X.zip.part` become `X.zip.part.zip` and
     * broke [AutoBackupRunner]'s own reopen of what it had just written. A
     * name that already ends `.zip` is left alone, matching the real
     * provider too. [write] and [rename] return whatever name the entry
     * actually ends up under, the way [BackupTarget] now requires.
     */
    private class FakeBackupTarget(
        override val label: String = "Fake Folder",
        var writeShouldThrow: Throwable? = null,
        private val renamesToEnforceZipExtension: Boolean = false,
    ) : BackupTarget {
        override val id: String = "fake"
        val files = mutableMapOf<String, ByteArray>()
        private var clock = 0L
        val timestamps = mutableMapOf<String, Long>()
        val deleted = mutableListOf<String>()

        private fun providerName(requested: String): String =
            if (renamesToEnforceZipExtension && !requested.endsWith(".zip")) "$requested.zip" else requested

        /** What the provider actually keeps of what was written: a lossy upload, say. */
        var keeps: (ByteArray) -> ByteArray = { it }

        override suspend fun write(fileName: String, body: suspend (OutputStream) -> Unit): String {
            writeShouldThrow?.let { throw it }
            val actualName = providerName(fileName)
            val out = ByteArrayOutputStream()
            body(out)
            files[actualName] = keeps(out.toByteArray())
            timestamps[actualName] = clock++
            return actualName
        }

        override suspend fun read(fileName: String): InputStream? = files[fileName]?.let { ByteArrayInputStream(it) }

        override suspend fun rename(fromName: String, toName: String): String {
            val bytes = files.remove(fromName) ?: error("no such file: $fromName")
            val at = timestamps.remove(fromName) ?: clock++
            val actualName = providerName(toName)
            files[actualName] = bytes
            timestamps[actualName] = at
            return actualName
        }

        override suspend fun list(): List<BackupTargetFile> =
            files.keys.map { name -> BackupTargetFile(name, timestamps.getValue(name)) }

        override suspend fun delete(fileName: String) {
            files.remove(fileName)
            timestamps.remove(fileName)
            deleted.add(fileName)
        }
    }

    private fun claim(id: String, clipId: String, at: Long) = ClaimEntity(
        id = id,
        sport = "skate",
        trickId = "kickflip",
        contextId = "flat",
        modifierIds = "",
        variantKey = "skate|kickflip|flat|",
        label = "Kickflip",
        clipId = clipId,
        sessionId = "session-1",
        performedAt = at,
        claimedAt = at,
        publishedAt = null,
        visibility = "PRIVATE",
        spotId = null,
        filmedByPubkey = null,
        caption = null,
        outcome = "LANDED",
    )

    private suspend fun addOneClaim() {
        db.claimDao().upsert(claim("claim-1", "clip-1", at = 1))
    }

    /** No file is left under a `.part` name once a run finishes, success or failure. */
    private fun assertNoPartsLeft(target: FakeBackupTarget) {
        assertTrue(target.files.keys.none { it.endsWith(AutoBackupRetention.PART_SUFFIX) })
    }

    @Test
    fun `an unseen fingerprint writes a backup and returns success`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget()

        val outcome = runner.run(target, enabledSports = setOf("skate"), identity = null, lastFingerprint = null)

        assertTrue(outcome is AutoBackupRunner.Outcome.Success)
        assertEquals(1, target.files.size)
        assertTrue(target.files.keys.single().startsWith(AutoBackupRetention.PREFIX))
        assertNoPartsLeft(target)
    }

    /**
     * The bug this session fixed: a document provider that appends `.zip`
     * onto a name not already ending in it (turning `X.zip.part` into
     * `X.zip.part.zip`, which [AutoBackupRunner] could then never reopen to
     * verify) used to make every automatic backup fail. [partNameFor] now
     * mints `X.part.zip`, which already ends `.zip` and such a provider
     * leaves alone -- and even if some other provider still renamed it, the
     * runner now trusts only the name [BackupTarget.write]/[BackupTarget
     * .rename] hand back, never the name it asked for.
     */
    @Test
    fun `a provider that appends the zip extension to a non-zip name still succeeds`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget(renamesToEnforceZipExtension = true)

        val outcome = runner.run(target, enabledSports = setOf("skate"), identity = null, lastFingerprint = null)

        assertTrue(outcome is AutoBackupRunner.Outcome.Success)
        assertEquals(1, target.files.size)
        val onlyFile = target.files.keys.single()
        assertEquals(outcome.fileName, onlyFile, "the reported name is what the target actually holds it under")
        assertTrue(onlyFile.endsWith(".zip"))
        assertFalse(onlyFile.endsWith(AutoBackupRetention.PART_SUFFIX), "the part.zip name was never left as the final one")
        assertNoPartsLeft(target)
    }

    /** The same renaming provider, across a skip and a second real write, still lets retention and skip-detection work. */
    @Test
    fun `a renaming provider still skips on no change and retains newest two`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget(renamesToEnforceZipExtension = true)
        val first = runner.run(target, enabledSports = emptySet(), identity = null, lastFingerprint = null)
            as AutoBackupRunner.Outcome.Success

        val skipped = runner.run(
            target,
            enabledSports = emptySet(),
            identity = null,
            lastFingerprint = first.fingerprint,
            lastBackupFileName = first.fileName,
        )
        assertTrue(skipped is AutoBackupRunner.Outcome.Skipped)
        assertEquals(1, target.files.size)

        db.claimDao().upsert(claim("claim-2", "clip-2", at = 2))
        val second = runner.run(
            target,
            enabledSports = emptySet(),
            identity = null,
            lastFingerprint = first.fingerprint,
            lastBackupFileName = first.fileName,
        ) as AutoBackupRunner.Outcome.Success

        db.claimDao().upsert(claim("claim-3", "clip-3", at = 3))
        val third = runner.run(
            target,
            enabledSports = emptySet(),
            identity = null,
            lastFingerprint = second.fingerprint,
            lastBackupFileName = second.fileName,
        ) as AutoBackupRunner.Outcome.Success

        assertEquals(2, target.files.size, "only the newest two completed backups remain")
        assertTrue(second.fileName in target.files.keys)
        assertTrue(third.fileName in target.files.keys)
        assertTrue(first.fileName !in target.files.keys)
        assertNoPartsLeft(target)
    }

    @Test
    fun `a matching fingerprint with its file still present skips without writing anything`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget()
        val first = runner.run(target, enabledSports = emptySet(), identity = null, lastFingerprint = null)
            as AutoBackupRunner.Outcome.Success

        val second = runner.run(
            target,
            enabledSports = emptySet(),
            identity = null,
            lastFingerprint = first.fingerprint,
            lastBackupFileName = first.fileName,
        )

        assertTrue(second is AutoBackupRunner.Outcome.Skipped)
        assertEquals(1, target.files.size, "nothing new was written")
    }

    /** Review round 1, P1-2: a fingerprint match alone is not enough -- the file it named might be gone. */
    @Test
    fun `a matching fingerprint whose file is missing writes anyway`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget()
        val first = runner.run(target, enabledSports = emptySet(), identity = null, lastFingerprint = null)
            as AutoBackupRunner.Outcome.Success
        target.files.clear() // the rider (or something else) deleted it

        val second = runner.run(
            target,
            enabledSports = emptySet(),
            identity = null,
            lastFingerprint = first.fingerprint,
            lastBackupFileName = first.fileName,
        )

        assertTrue(second is AutoBackupRunner.Outcome.Success)
        assertEquals(1, target.files.size)
    }

    @Test
    fun `no lastBackupFileName never skips, even with a matching fingerprint`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget()
        val first = runner.run(target, enabledSports = emptySet(), identity = null, lastFingerprint = null)
            as AutoBackupRunner.Outcome.Success

        val second = runner.run(
            target,
            enabledSports = emptySet(),
            identity = null,
            lastFingerprint = first.fingerprint,
            lastBackupFileName = null,
        )

        assertTrue(second is AutoBackupRunner.Outcome.Success)
    }

    @Test
    fun `a changed fingerprint writes again even with a prior success`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget()
        val first = runner.run(target, enabledSports = emptySet(), identity = null, lastFingerprint = null)
            as AutoBackupRunner.Outcome.Success

        // Something changes: a second claim.
        db.claimDao().upsert(claim("claim-2", "clip-2", at = 2))

        val second = runner.run(
            target,
            enabledSports = emptySet(),
            identity = null,
            lastFingerprint = first.fingerprint,
            lastBackupFileName = first.fileName,
        )

        assertTrue(second is AutoBackupRunner.Outcome.Success)
        assertTrue(second.fingerprint != first.fingerprint)
    }

    /** Review round 1, P1-1: an edit to an existing row must move the fingerprint even though the count does not. */
    @Test
    fun `editing a claim's caption changes the fingerprint though the row count does not`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget()
        val first = runner.run(target, enabledSports = emptySet(), identity = null, lastFingerprint = null)
            as AutoBackupRunner.Outcome.Success

        db.claimDao().upsert(claim("claim-1", "clip-1", at = 1).copy(caption = "landed clean"))

        val second = runner.run(
            target,
            enabledSports = emptySet(),
            identity = null,
            lastFingerprint = first.fingerprint,
            lastBackupFileName = first.fileName,
        )

        assertTrue(second is AutoBackupRunner.Outcome.Success)
    }

    @Test
    fun `a truncated zip directory fails verification and leaves the previous backup in place`() = runTest {
        val target = FakeBackupTarget()
        val first = runner.run(target, emptySet(), null, null) as AutoBackupRunner.Outcome.Success
        // The entries and their CRCs are intact, but the end of central directory is gone.
        target.keeps = { it.copyOf(it.size - 22) }
        addOneClaim()

        val result = runner.run(target, emptySet(), null, first.fingerprint, first.fileName)

        assertTrue(result is AutoBackupRunner.Outcome.Failed)
        assertEquals(setOf(first.fileName), target.files.keys)
    }

    @Test
    fun `changing the rider named in identity json triggers a fresh export`() = runTest {
        val target = FakeBackupTarget()
        val first = runner.run(target, emptySet(), BackupIdentity("a".repeat(64)), null)
            as AutoBackupRunner.Outcome.Success
        val nextRider = BackupIdentity("b".repeat(64))
        val result = runner.run(target, emptySet(), nextRider, first.fingerprint, first.fileName)

        assertTrue(result is AutoBackupRunner.Outcome.Success)
        assertEquals(nextRider, BackupIdentity.parse(identityEntry(target.files.getValue(result.fileName))))
    }

    @Test
    fun `a legacy key flag forces replacement even if the fingerprint matches`() = runTest {
        val target = FakeBackupTarget()
        val identity = BackupIdentity("a".repeat(64))
        val first = runner.run(target, emptySet(), identity, null) as AutoBackupRunner.Outcome.Success
        val result = runner.run(target, emptySet(), identity, first.fingerprint, first.fileName, lastBackupIncludedIdentity = true)

        assertTrue(result is AutoBackupRunner.Outcome.Success)
        assertEquals(setOf(result.fileName), target.files.keys)
        assertFalse(first.fileName in target.files)
    }

    @Test
    fun `a zip that lost a clip video on the way fails verification`() = runTest {
        db.sourceVideoDao().upsert(dev.forgesworn.skative.data.db.SourceVideoEntity("source-1", "a".repeat(64), 1, 3_000, 1080, 1920, null, null, null))
        db.clipDao().upsert(dev.forgesworn.skative.data.db.ClipEntity(
            id = "clip-1", sourceVideoId = "source-1", trimStartMs = 0, trimEndMs = 3_000,
            filePath = mediaStorage.clipFile("clip-1").absolutePath, thumbnailPath = mediaStorage.thumbFile("clip-1").absolutePath,
            stickerFrameMs = 0, stickerCropX = 0f, stickerCropY = 0f, stickerCropSize = 1f, sha256 = "b".repeat(64), createdAt = 1,
        ))
        mediaStorage.clipFile("clip-1").apply { parentFile?.mkdirs() }.writeBytes(byteArrayOf(1, 2, 3))
        val target = FakeBackupTarget().apply {
            keeps = { bytes ->
                val out = ByteArrayOutputStream()
                java.util.zip.ZipOutputStream(out).use { writer ->
                    java.util.zip.ZipInputStream(ByteArrayInputStream(bytes)).use { reader ->
                        var entry = reader.nextEntry
                        while (entry != null) {
                            if (!entry.name.startsWith("clips/")) {
                                writer.putNextEntry(java.util.zip.ZipEntry(entry.name))
                                reader.copyTo(writer)
                                writer.closeEntry()
                            }
                            entry = reader.nextEntry
                        }
                    }
                }
                out.toByteArray()
            }
        }

        val outcome = runner.run(target, enabledSports = setOf("skate"), identity = null, lastFingerprint = null)

        assertTrue(outcome is AutoBackupRunner.Outcome.Failed, "got $outcome")
        assertTrue(target.files.isEmpty())
    }

    @Test
    fun `a target that throws is a readable failure, not a crash`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget(writeShouldThrow = SecurityException("permission revoked"))

        val outcome = runner.run(target, enabledSports = emptySet(), identity = null, lastFingerprint = null)

        assertTrue(outcome is AutoBackupRunner.Outcome.Failed)
        assertEquals("permission revoked", outcome.message)
    }

    /** Review round 1, P2-6: a cancelled run is not a failure and records nothing. */
    @Test
    fun `a cancelled write rethrows and never reports a failure`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget(writeShouldThrow = CancellationException("stopped"))

        var caught: Throwable? = null
        val outcome = try {
            runner.run(target, enabledSports = emptySet(), identity = null, lastFingerprint = null)
        } catch (c: CancellationException) {
            caught = c
            null
        }

        assertTrue(caught is CancellationException)
        assertEquals(null, outcome)
        assertTrue(target.files.isEmpty(), "nothing was left behind to be mistaken for a result")
    }

    @Test
    fun `retention runs after a write, only on this feature's own files`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget()
        target.files["someone-elses-file.zip"] = ByteArray(0)
        target.timestamps["someone-elses-file.zip"] = -100

        // Three prior automatic backups already in the folder.
        repeat(3) { i ->
            val name = AutoBackupRetention.fileNameFor(i.toLong())
            target.files[name] = ByteArray(0)
            target.timestamps[name] = i.toLong()
        }

        val outcome = runner.run(target, enabledSports = emptySet(), identity = null, lastFingerprint = null)

        assertTrue(outcome is AutoBackupRunner.Outcome.Success)
        assertTrue("someone-elses-file.zip" in target.files, "never touches a file this feature did not write")
        assertEquals(2, target.files.keys.count { it.startsWith(AutoBackupRetention.PREFIX) })
    }

    @Test
    fun `a stale part left by a crashed run is swept up`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget()
        val stalePart = AutoBackupRetention.partNameFor(AutoBackupRetention.fileNameFor(0))
        target.files[stalePart] = ByteArray(0)
        target.timestamps[stalePart] = 0

        runner.run(target, enabledSports = emptySet(), identity = null, lastFingerprint = null, now = 2 * 24L * 60 * 60 * 1000)

        assertTrue(stalePart !in target.files, "a day-old .part from a run that never finished is cleaned up")
    }

    @Test
    fun `no identity is included unless one is passed`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget()

        runner.run(target, enabledSports = emptySet(), identity = null, lastFingerprint = null)

        val zipBytes = target.files.values.single()
        assertFalse(containsIdentityEntry(zipBytes), "off by default is the whole point of the setting")
    }

    @Test
    fun `an automatic zip names the rider by pubkey and carries no key`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget()

        val outcome = runner.run(
            target,
            enabledSports = emptySet(),
            identity = BackupIdentity(pubkeyHex = "b".repeat(64)),
            lastFingerprint = null,
        ) as AutoBackupRunner.Outcome.Success

        val entry = identityEntry(target.files.getValue(outcome.fileName))
        assertEquals(BackupIdentity("b".repeat(64)), BackupIdentity.parse(entry))
        assertFalse(entry.orEmpty().contains("secret", ignoreCase = true), "a backup must never carry a key: $entry")
        assertFalse(outcome.includedIdentity, "no zip this build writes carries a key")
    }

    /**
     * Review round 1, P1-2, and §45: the last automatic zip carried a key
     * (0.3.x with the identity setting on), so the first run of a build that
     * never writes one prunes every other automatic zip, not just the usual
     * newest two.
     */
    @Test
    fun `a key-bearing zip from an older build is pruned on the next run`() = runTest {
        addOneClaim()
        val target = FakeBackupTarget()
        val older = runner.run(target, enabledSports = emptySet(), identity = null, lastFingerprint = null, now = 0)
            as AutoBackupRunner.Outcome.Success

        val next = runner.run(
            target,
            enabledSports = emptySet(),
            identity = BackupIdentity(pubkeyHex = "b".repeat(64)),
            lastFingerprint = older.fingerprint,
            lastBackupFileName = older.fileName,
            lastBackupIncludedIdentity = true,
            now = 24L * 60 * 60 * 1000,
        )

        assertTrue(next is AutoBackupRunner.Outcome.Success)
        assertEquals(1, target.files.size, "the older, possibly key-bearing zip is gone")
        assertTrue(older.fileName !in target.files.keys)
    }

    private fun identityEntry(zipBytes: ByteArray): String? {
        java.util.zip.ZipInputStream(zipBytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == BackupIdentity.ENTRY) return zip.readBytes().toString(Charsets.UTF_8)
                entry = zip.nextEntry
            }
        }
        return null
    }

    private fun containsIdentityEntry(zipBytes: ByteArray): Boolean {
        var found = false
        java.util.zip.ZipInputStream(zipBytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == BackupIdentity.ENTRY) found = true
                entry = zip.nextEntry
            }
        }
        return found
    }
}
