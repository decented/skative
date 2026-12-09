package dev.forgesworn.skative.media.roll

import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.media.MediaGeometry
import java.io.File
import java.net.URI

/**
 * Where a take's file ends up once a clip has been cut out of it
 * (decisions-v0.2 §25m).
 *
 * §25m's objection: Keep wrote the whole window into the gallery and the trim
 * then wrote the same footage again, so a rider who wanted three seconds out
 * of a fifteen-second Keep had both for ever. Since §25m the Keep writes into
 * the app's own `takes` directory and the rider is asked once, on the save
 * step, what should become of it -- discard by default, or keep the full take
 * in the gallery, which is what used to happen to every one of them.
 *
 * Pure, and about files rather than about Android, because this is the code
 * that decides whether a rider's footage still exists.
 */
internal object TakeChoice {

    /** Where the one copy of the take's footage lives once the save is done. */
    enum class TakeHome {
        /** Still in `takes`, waiting for [TakeSweep]: the default, discarded. */
        TAKE,

        /** The trim reused it, so the clip's own file *is* the take. */
        CLIP,

        /** `Movies/Skative/roll-*.mp4`, because the rider asked to keep it. */
        GALLERY,
    }

    /**
     * What to do with the take after the clip's row has been written.
     *
     * [reusedAsClip] is [reusesTake]'s answer as it actually played out: the
     * take file has already become the clip file, so there is nothing left in
     * `takes` to copy or to delete, and a gallery copy is made from the clip.
     */
    data class Disposal(
        val home: TakeHome,
        /** Whether `takes` still holds a file that is now redundant. */
        val deleteTakeFile: Boolean,
    ) {
        val copyToGallery: Boolean get() = home == TakeHome.GALLERY
    }

    fun disposalOf(keepInGallery: Boolean, reusedAsClip: Boolean): Disposal {
        val home = when {
            keepInGallery -> TakeHome.GALLERY
            reusedAsClip -> TakeHome.CLIP
            else -> TakeHome.TAKE
        }
        // Only the case where a second file was written and the footage now
        // lives in the gallery: the take in `takes` is a third copy of it.
        // A discarded take is left for the sweep, which is what keeps it
        // cuttable for the few days §25m promises.
        return Disposal(home = home, deleteTakeFile = home == TakeHome.GALLERY && !reusedAsClip)
    }

    /**
     * Whether the clip can *be* the take rather than a second identical file.
     *
     * §25m's last piece of waste: "in the common single-clip case, when the
     * trim range is the whole take and nothing needs re-encoding, the saved
     * take **is** the clip". Three things have to hold. The cut has to cover
     * the whole of the source, or the clip would carry footage the rider cut
     * off. The rider must not have turned it, because that quarter turn is
     * baked into the exported file. And the source has to be inside the export
     * cap, or the clip would be bigger than every other clip in the scrapbook.
     *
     * [takeInHand] is the rest of it: only a file this app wrote into its own
     * `takes` directory may be moved. A picker import's source belongs to the
     * rider's gallery (§7) and is never ours to take.
     */
    fun reusesTake(
        takeInHand: Boolean,
        trimStartMs: Long,
        trimEndMs: Long,
        durationMs: Long,
        rotationDegrees: Int,
        width: Int,
        height: Int,
        maxShortSide: Int = MediaGeometry.MAX_SHORT_SIDE,
    ): Boolean {
        if (!takeInHand || durationMs <= 0L) return false
        if (trimStartMs > 0L || trimEndMs < durationMs) return false
        if (ClipRotation.normalise(rotationDegrees) != ClipRotation.NONE) return false
        return MediaGeometry.exportPlan(width, height, rotationDegrees, maxShortSide).presentationSize == null
    }

    /**
     * Puts the clip's file on disk, and says whether the take became it.
     *
     * The seam [dev.forgesworn.skative.media.ClipTrimmer] sits behind: when
     * the take is reused nothing is re-encoded at all, and when the move fails
     * -- a `takes` file the OS reclaimed between the check and the rename --
     * the trim runs as it always did rather than the save failing.
     */
    suspend fun clipFileFrom(
        take: File?,
        clipFile: File,
        reuse: Boolean,
        /**
         * Where the note saying "this take is now that clip" goes: the marker
         * beside the take, [markerFor]. Written before the move and removed
         * when the clip's row is committed, it is the only thing that survives
         * the process dying half way through a save -- see [markerFor].
         */
        marker: File? = null,
        /**
         * Called the instant the take has become the clip, and before anything
         * else can fail: from here on that file is the only copy of the
         * footage, and whoever tidies up after a save that does not finish has
         * to know to put it back rather than delete it.
         */
        onReuse: () -> Unit = {},
        trim: suspend () -> Unit,
    ): Boolean {
        if (reuse && take != null && adopt(take, clipFile, marker)) {
            onReuse()
            return true
        }
        trim()
        return false
    }

    /**
     * The note that says a take has become a clip, and which clip.
     *
     * `takes/<sourceVideoId>.moved`, holding the clip's id. In-memory state
     * does not survive the process being reaped between the move and the row
     * that names the clip, and without a note on disk what is left at the next
     * launch is a file in `clips` no row mentions -- which is exactly what
     * [dev.forgesworn.skative.media.MediaSweep] deletes. That is the rider's
     * only copy of the take, so the note is what turns that deletion into a
     * move back (see [restoreAdopted] in [TakeSweep]).
     */
    fun markerFor(takesDir: File, sourceVideoId: String): File =
        File(takesDir, "$sourceVideoId$MOVED_SUFFIX")

    /** How a file's place is written into a source video's row. */
    fun uriOf(file: File): String = file.toURI().toString()

    /**
     * The file a source video's row points at, when it points at one of ours.
     *
     * Both spellings of a file URI round-trip through [java.net.URI], so this
     * agrees with itself whether the row was written by [uriOf] or by
     * Android's own `Uri.fromFile`.
     */
    fun fileAt(contentUri: String?): File? = contentUri
        ?.takeIf { it.startsWith("file:") }
        ?.let { runCatching { File(URI(it)) }.getOrNull() }

    /**
     * Takes a clip's file back as a take (§25m), when the claim it belonged to
     * has been deleted and a source video row still points at it.
     *
     * The whole-take case makes one file do two jobs, and deleting the claim
     * would otherwise take the rider's saved take off the shelf with it. The
     * file's own timestamp is reset, so the sweep gives it the full few days
     * from the moment it became a take again rather than from when it was
     * filmed.
     */
    fun reclaim(clipFile: File, takeFile: File): Boolean {
        if (!clipFile.isFile) return false
        if (!move(clipFile, takeFile)) return false
        takeFile.setLastModified(System.currentTimeMillis())
        return true
    }

    /**
     * Moves [take] onto [clipFile], leaving [marker] behind to say so.
     *
     * A rename when they are on the same volume, which they are -- both are
     * the app's own external files directory -- and a copy when some device
     * says otherwise. The marker is written *first*: a marker with no move is
     * a note about a clip that does not exist, which the restore ignores, and
     * a move with no marker is footage nothing will ever put back.
     */
    private fun adopt(take: File, clipFile: File, marker: File?): Boolean = runCatching {
        if (!take.isFile) return false
        marker?.let { note ->
            note.parentFile?.mkdirs()
            note.writeText(clipFile.nameWithoutExtension)
        }
        if (!move(take, clipFile)) {
            runCatching { marker?.delete() }
            return false
        }
        // A rename carries the take's own timestamp with it, and a clip file
        // that claims to be three days old is one the orphan sweep's grace
        // period does not protect while the save is still running.
        clipFile.setLastModified(System.currentTimeMillis())
        true
    }.getOrDefault(false)

    private fun move(from: File, to: File): Boolean {
        to.parentFile?.mkdirs()
        if (to.exists()) to.delete()
        if (from.renameTo(to)) return true
        from.copyTo(to, overwrite = true)
        from.delete()
        return to.isFile
    }

    /** What a marker file is called, after the source video's id. */
    internal const val MOVED_SUFFIX = ".moved"
}
