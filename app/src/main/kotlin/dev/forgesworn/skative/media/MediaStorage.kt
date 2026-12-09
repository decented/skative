package dev.forgesworn.skative.media

import android.content.Context
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.media.roll.QuickKeep
import dev.forgesworn.skative.media.roll.TakeChoice
import dev.forgesworn.skative.media.roll.TakeSweep
import java.io.File

/**
 * Where trimmed clips, thumbnails and sticker crops live: the app's external
 * files directory (decisions-v0.2 §7). Source videos are never copied.
 */
class MediaStorage(private val context: Context) {

    internal fun isOwnProviderUri(value: String): Boolean =
        android.net.Uri.parse(value).authority?.equals("${context.packageName}.fileprovider", ignoreCase = true) == true

    val clipsDir: File get() = dir("clips")

    val thumbsDir: File get() = dir("thumbs")

    val stickersDir: File get() = dir("stickers")

    /**
     * Where a restore extracts to before anything is committed.
     *
     * Beside the media directories rather than in the cache, so the move at the
     * end is a rename on the same filesystem and the OS cannot reclaim half an
     * import mid-restore.
     */
    val stagingDir: File get() = dir("staging")

    /**
     * A kept roll's shelf thumbnail, and -- since §25m -- the picture for a
     * take that has not been tagged yet. Disposable either way: the shelf
     * falls back to a placeholder.
     */
    val rollThumbsDir: File get() = dir("rollthumbs")

    /**
     * Where a Keep's window lands (decisions-v0.2 §25m).
     *
     * §16 wrote it straight into the rider's gallery and the trim then wrote
     * the same footage a second time. Now the take is the app's until the
     * rider says otherwise on the save step: it is not in the gallery, it goes
     * with an uninstall, and [dev.forgesworn.skative.media.roll.TakeSweep]
     * clears out the ones nothing is cutting from any more.
     *
     * Beside the clips rather than in `cacheDir`, for the same reason
     * [stagingDir] is: a take is on the same volume as the clip it becomes, so
     * the whole-take case is a rename rather than a second 30 MB file, and the
     * OS cannot reclaim the footage from under a rider who is still tagging it.
     */
    val takesDir: File get() = dir("takes")

    /**
     * Where the rider's own tutorial videos live (§29a): `filesDir/tutorials`,
     * which none of the clip sweeps lists. Not [dir]'s external storage: a
     * tutorial is not a clip, so nothing that clears out clips, thumbs,
     * stickers, rolls or takes may ever reach it, and a file here is named by
     * its tutorial's id. [sweepTutorials] is its own, keyed on tutorial rows.
     */
    val tutorialsDir: File get() = privateDir("tutorials")

    fun tutorialFile(tutorialId: String): File = File(tutorialsDir, "$tutorialId.mp4")

    val partsDir: File get() = privateDir("parts")
    fun partFile(id: String): File = File(partsDir, "$id.mp4")
    fun partPosterFile(id: String): File = File(partsDir, "$id.jpg")

    fun clipFile(clipId: String): File = File(clipsDir, "$clipId.mp4")

    /** A take's file, named by the source video it was registered as. */
    fun takeFile(sourceVideoId: String): File = File(takesDir, "$sourceVideoId.mp4")

    fun rollThumbFile(sourceVideoId: String): File = File(rollThumbsDir, "$sourceVideoId.jpg")

    fun thumbFile(clipId: String): File = File(thumbsDir, "$clipId.jpg")

    fun stickerFile(clipId: String): File = File(stickersDir, "$clipId.jpg")

    /** Removes every file belonging to a clip that no claim references any more. */
    fun deleteFilesFor(clip: Clip) {
        listOf(clip.filePath, clip.thumbnailPath, stickerFile(clip.id).absolutePath)
            .map(::File)
            .forEach { if (it.exists()) it.delete() }
    }

    /**
     * The files a save that never finished left behind.
     *
     * Not [deleteFilesFor]: there is no [Clip] to pass, because the row is the
     * last thing a save writes and the whole point is that it never got there.
     */
    fun deletePartial(clipId: String) {
        listOf(clipFile(clipId), thumbFile(clipId), stickerFile(clipId))
            .forEach { if (it.exists()) it.delete() }
    }

    /**
     * Everything on disk that no row names any more. Blocking; call it off the
     * main thread.
     *
     * A clip's three files are written before its row is, so a save that is
     * killed half way -- the rider tapped back, the process was reaped mid-trim
     * -- leaves files nothing will ever look at again, and a retry mints a new
     * id rather than landing on the same one. Rolls leave the same litter in
     * `rollthumbs` whenever a restore or an import ends up not keeping the
     * source row it was written for.
     *
     * Returns how many files were removed, which is the only thing worth
     * logging about a sweep.
     */
    fun sweepOrphans(knownClipIds: Set<String>, knownSourceIds: Set<String>): Int =
        MediaSweep.sweep(
            listOf(
                clipsDir to knownClipIds,
                thumbsDir to knownClipIds,
                stickersDir to knownClipIds,
                rollThumbsDir to knownSourceIds,
            ),
        )

    /**
     * The tutorial videos nothing names any more (§29a). Blocking, and swept
     * at launch beside [sweepOrphans].
     *
     * A tutorial's file is written before its row, so a transcode the OS
     * killed while the rider was in another app -- or a delete whose file
     * delete failed -- leaves up to 200 MB here that no screen will ever
     * show. Its own sweep, of `tutorials/` alone. [ownTutorials] is every own
     * tutorial row on this phone, of every login (they all share the
     * directory), as its id and the path it names: a file named by either is
     * never touched, and nor is one younger than [MediaSweep]'s grace hour,
     * a transcode that may still be writing it.
     */
    fun sweepTutorials(ownTutorials: List<Pair<String, String?>>): Int {
        val known = ownTutorials.flatMapTo(mutableSetOf()) { (id, path) ->
            listOfNotNull(id, path?.let { File(it).nameWithoutExtension })
        }
        return MediaSweep.sweep(listOf(tutorialsDir to known))
    }

    /**
     * The wreckage of a restore that never finished. Blocking, like
     * [sweepOrphans], and swept at launch beside it.
     *
     * A restore extracts the whole zip into `staging/restore-<millis>/` and
     * tidies it in a `finally` -- which never runs when Android reaps the
     * process, and extracting a multi-gigabyte scrapbook is exactly when that
     * happens. Nothing else has ever touched this directory, so what was left
     * behind was the rider's clips taking up the space twice and, if the
     * backup carried one, their secret key sitting in the clear in a
     * directory reachable over USB.
     *
     * Only directories older than the grace period, for [MediaSweep]'s own
     * reason: a restore that is still running must not have its staging
     * deleted out from under it.
     */
    fun sweepAbandonedRestores(): Int = MediaSweep.sweepStale(stagingDir, RESTORE_PREFIX)

    /**
     * The takes nothing is cutting from any more (§25m). Blocking, and swept
     * at launch beside [sweepOrphans].
     *
     * [clipCounts] is how many clips name each source video and [trainSources]
     * the sources the trains are built from; [dev.forgesworn.skative.media.roll.TakeSweep]
     * is the rule, and it is where the reasoning lives.
     */
    fun sweepTakes(
        clipCounts: Map<String, Int>,
        trainSources: Set<String>,
        toSortSources: Set<String> = emptySet(),
    ): Set<String> = TakeSweep.sweep(takesDir, clipCounts, trainSources, toSortSources = toSortSources)

    /** The note that says a take is a quick keep whose row may not be written yet (§38c). */
    fun quickKeepMarker(sourceVideoId: String): File = QuickKeep.markerFor(takesDir, sourceVideoId)

    /** Every [QuickKeep] note in `takes`, for the launch to look at. */
    fun quickKeepMarkers(): List<File> = QuickKeep.markers(takesDir)

    /**
     * The takes a save was holding when the process died (§25m), put back
     * before anything else is swept.
     *
     * Runs first at launch, because the file it is rescuing is one the orphan
     * sweep would otherwise delete: see [TakeSweep.restoreAdopted]. Returns the
     * source ids whose take came back, so their rows can be pointed at it
     * again.
     */
    fun restoreAdoptedTakes(knownClipIds: Set<String>): Set<String> =
        TakeSweep.restoreAdopted(takesDir, clipsDir, knownClipIds)

    /**
     * Everything on disk that belongs to a roll the rider has just removed
     * from the shelf: its take, its shelf thumbnail, and both notes that sit
     * beside a take ([quickKeepMarker], [takeMarker]). Blocking; call it off
     * the main thread.
     *
     * The caller has already established that nothing is cut from the roll
     * and no train is built from it. Without this the files sat in `takes`
     * until [sweepTakes] reached them days later, 28 MB of footage nothing in
     * the app could open any more (device check 2026-10-01). A file that will
     * not delete is left for the sweep, as before.
     */
    fun deleteRollFiles(sourceVideoId: String) {
        listOf(
            takeFile(sourceVideoId),
            rollThumbFile(sourceVideoId),
            quickKeepMarker(sourceVideoId),
            takeMarker(sourceVideoId),
        ).forEach { file -> runCatching { file.delete() } }
    }

    /** Where a take that is being trimmed has gone, if anywhere (§25m). */
    fun takeMarker(sourceVideoId: String): File = TakeChoice.markerFor(takesDir, sourceVideoId)

    private fun privateDir(name: String): File =
        (context as? dev.forgesworn.skative.data.RiderStorage)?.privateMediaDir(name)
            ?: File(context.filesDir, name).also { it.mkdirs() }

    private fun dir(name: String): File =
        (context.getExternalFilesDir(name) ?: privateDir(name)).also { it.mkdirs() }

    companion object {
        /** What one restore's staging directory is called, before its timestamp. */
        const val RESTORE_PREFIX: String = "restore-"
    }
}

/**
 * The sweep itself, as directories and names rather than as Android.
 *
 * Separate from [MediaStorage] so the rule that decides what is litter can be
 * tested against a temp directory -- deleting the wrong file here is deleting
 * a rider's clip.
 */
internal object MediaSweep {

    /**
     * How young a file has to be to be given the benefit of the doubt.
     *
     * A trim, two frame decodes and a hash of a 60-second 1080p clip is a slow
     * minute on a cold phone, and a sweep that ran while one was in flight
     * would delete the file the save is still writing. An hour is far longer
     * than any save and far shorter than the next launch.
     */
    const val GRACE_MILLIS: Long = 60L * 60L * 1_000L

    /** Each directory with the set of ids that are still spoken for. */
    fun sweep(dirs: List<Pair<File, Set<String>>>, nowMillis: Long = System.currentTimeMillis()): Int =
        dirs.sumOf { (dir, known) -> sweep(dir, known, nowMillis) }

    private fun sweep(dir: File, known: Set<String>, nowMillis: Long): Int =
        dir.listFiles().orEmpty().count { file ->
            file.isFile &&
                file.nameWithoutExtension !in known &&
                nowMillis - file.lastModified() >= GRACE_MILLIS &&
                file.delete()
        }

    /**
     * Whole directories rather than files: what an abandoned restore leaves in
     * `staging`.
     *
     * A directory's own timestamp moves every time something is written into
     * it, so an extraction still in flight is young however long it has been
     * running, and one nothing has touched for [GRACE_MILLIS] is wreckage.
     *
     * Returns how many directories went.
     */
    fun sweepStale(parent: File, prefix: String, nowMillis: Long = System.currentTimeMillis()): Int =
        parent.listFiles().orEmpty().count { child ->
            child.isDirectory &&
                child.name.startsWith(prefix) &&
                nowMillis - child.lastModified() >= GRACE_MILLIS &&
                child.deleteRecursively()
        }
}
