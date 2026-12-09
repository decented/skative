package dev.forgesworn.skative.data.export

import android.content.Context
import dev.forgesworn.skative.data.OnboardingPreferences
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.media.MediaStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream

/** Older installs used one database and media tree for everyone. Only explicit recovery opens them. */
internal class SharedScrapbookArchive(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("skative_shared_archive", Context.MODE_PRIVATE)

    fun availableTo(owner: String): Boolean =
        app.getDatabasePath(SkativeDatabase.NAME).isFile &&
            (prefs.getString("owner", null)?.equals(owner, ignoreCase = true) != false)

    /**
     * Whether [owner] may still claim it. Once a claim has finished it is not
     * offered again: a second merge would bring back every clip the rider has
     * deleted since. The archive itself stays, for export.
     */
    fun claimableBy(owner: String): Boolean = availableTo(owner) && !prefs.getBoolean(CLAIMED, false)

    /**
     * Takes away the copy a claim the process did not survive left in [cacheDir]: it may hold
     * several riders' scrapbooks. A no-op while a claim is running, since that copy is in use.
     */
    fun sweep(cacheDir: File) {
        if (!lock.tryLock()) return
        try { removeCopies(cacheDir) } finally { lock.unlock() }
    }

    private fun removeCopies(cacheDir: File) {
        cacheDir.listFiles { file -> file.name.startsWith(TEMP_PREFIX) && file.name.endsWith(".zip") }
            ?.forEach { runCatching { it.delete() } }
    }

    suspend fun export(owner: String, stream: OutputStream): ScrapbookExporter.ExportSummary = lock.withLock {
        check(availableTo(owner)) { "The earlier scrapbook is unavailable for this account." }
        write(stream)
    }

    suspend fun claim(owner: String, cacheDir: File, importer: ScrapbookImporter): RestoreSummary = lock.withLock {
        withContext(Dispatchers.IO) {
            check(claimableBy(owner)) { "The earlier scrapbook is unavailable for this account." }
            removeCopies(cacheDir)
            // Reserve before copying, so a claim the process did not survive is retryable by this
            // rider and nobody else. One that fails gives the reservation back: a failure must not
            // lock the archive's real owner out.
            val previous = prefs.getString("owner", null)
            check(prefs.edit().putString("owner", owner.lowercase()).commit()) { "Could not reserve the earlier scrapbook." }
            val zip = File.createTempFile(TEMP_PREFIX, ".zip", cacheDir)
            try {
                zip.outputStream().use { write(it) }
                val summary = zip.inputStream().use { importer.restore(it, owner = owner) }
                prefs.edit().putBoolean(CLAIMED, true).commit()
                summary
            } catch (failure: Throwable) {
                prefs.edit().putString("owner", previous).commit()
                throw failure
            } finally {
                zip.delete()
            }
        }
    }

    private suspend fun write(stream: OutputStream): ScrapbookExporter.ExportSummary = withContext(Dispatchers.IO) {
        val sports = OnboardingPreferences(app).enabledSports.first().mapTo(mutableSetOf()) { it.id }
        val db = SkativeDatabase.build(app)
        try {
            ScrapbookExporter(db, MediaStorage(app)).export(stream, sports, includeArchivedTakes = true)
        } finally {
            db.close()
        }
    }

    private companion object {
        val lock = Mutex()
        const val CLAIMED = "claimed"
        const val TEMP_PREFIX = "earlier-scrapbook-"
    }
}
