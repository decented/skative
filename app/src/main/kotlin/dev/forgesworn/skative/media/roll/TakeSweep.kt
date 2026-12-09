package dev.forgesworn.skative.media.roll

import java.io.File

/**
 * What the launch-time sweep is allowed to do with a take (decisions-v0.2
 * §25m).
 *
 * Since §25m a Keep writes into the app's own `takes` directory rather than
 * the rider's gallery, and the file's job is over once a clip has been cut out
 * of it. It is not deleted at the save, though: a take is unfinished business
 * for a few days -- a train being built out of it, a second trick the rider
 * has not got round to cutting yet -- and a take deleted the moment the first
 * clip was written would take both of those with it.
 *
 * So the file is left where it is and this decides, at the next launch,
 * whether anything still points at it. A directory of files named by their
 * source video's id, a count of the clips cut from each and the sources the
 * trains name: no Android, so the rule that deletes a rider's footage can be
 * tested.
 */
internal object TakeSweep {

    /**
     * How long a take is left alone before nothing pointing at it is taken as
     * the rider having moved on.
     *
     * §25m's "after a few days". Long enough to cover the session and the
     * evening after it -- the rider who films on Saturday and sits down with
     * the footage on Sunday still has the take -- and short enough that a
     * phone is not carrying a fortnight of 30 MB windows around.
     */
    const val KEEP_MILLIS: Long = 3L * 24L * 60L * 60L * 1_000L

    /**
     * Whether the take belonging to a source video can go.
     *
     * [clipCount] is how many clips name it. Nought is a take the rider never
     * tagged -- they kept it, walked away, and never came back to it. One is
     * the ordinary save: the clip is written, the take has done its job, and
     * §25m's default is that it goes. **Two or more is the rider cutting a
     * second trick out of the same take**, which is the case the whole shape
     * exists to protect, so the take stays for as long as that is true.
     *
     * [inTrain] is the same protection for §15: a train is segments cut out of
     * one source video, and cutting the rest of them needs the file.
     *
     * [awaitingSort] is §38c: a quick keep nobody has sorted yet is a take
     * the rider *meant* to come back to, so the three-day clock does not
     * apply to it at all -- the rider decides, in To sort, by tagging it
     * (it then has a clip, and the rules above take over from that point)
     * or discarding it (its row goes, and the take is swept on the ordinary
     * rule, a few days after it was kept).
     */
    fun isSweepable(clipCount: Int, inTrain: Boolean, ageMillis: Long, awaitingSort: Boolean = false): Boolean =
        !awaitingSort && !inTrain && clipCount < KEPT_CLIP_COUNT && ageMillis >= KEEP_MILLIS

    /**
     * Applies [isSweepable] to a directory of takes, each file named by its
     * source video's id.
     *
     * Returns the ids whose file went, because the row that pointed at it is
     * now pointing at nothing: the caller clears its `contentUri` so the shelf
     * does not draw a tile that will never open.
     *
     * [toSortSources] are the quick keeps whose rows say they are still
     * waiting (§38c). A take with a [QuickKeep] note beside it is left alone
     * too, whatever the rows say: that is a quick keep whose row was never
     * written, and the note is the only thing that knows it is one.
     */
    fun sweep(
        takesDir: File,
        clipCounts: Map<String, Int>,
        trainSources: Set<String>,
        nowMillis: Long = System.currentTimeMillis(),
        toSortSources: Set<String> = emptySet(),
    ): Set<String> {
        val noted = QuickKeep.guarded(takesDir)
        return takesDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(TAKE_SUFFIX) }
            .filter { file ->
                val sourceId = file.nameWithoutExtension
                isSweepable(
                    clipCount = clipCounts[sourceId] ?: 0,
                    inTrain = sourceId in trainSources,
                    ageMillis = nowMillis - file.lastModified(),
                    awaitingSort = sourceId in toSortSources || sourceId in noted,
                ) && file.delete()
            }
            .mapTo(mutableSetOf()) { it.nameWithoutExtension }
    }

    /**
     * Puts back the takes a save was still holding when the process died
     * (§25m).
     *
     * The whole-take case moves the take into `clips/<clipId>.mp4` and writes
     * a marker saying so ([TakeChoice.markerFor]); the clip's row is written
     * seconds later and the marker goes. In between, the phone can be reaped
     * -- and what is left is a file in `clips` that no row names, which the
     * orphan sweep deletes. It is the rider's only copy of that take.
     *
     * So every marker is looked at before anything else is swept. A marker
     * whose clip **is** in the scrapbook is a save that finished: the marker is
     * stale and goes. A marker whose clip is not is a save that never got
     * there: the file goes back to being a take, and the trim can be done
     * again. A marker whose file is nowhere at all is just a note, and goes.
     *
     * Returns the source ids whose take came back.
     */
    fun restoreAdopted(takesDir: File, clipsDir: File, knownClipIds: Set<String>): Set<String> =
        takesDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(TakeChoice.MOVED_SUFFIX) }
            .mapNotNull { marker ->
                val sourceId = marker.nameWithoutExtension
                val clipId = runCatching { marker.readText().trim() }.getOrNull().orEmpty()
                val clipFile = File(clipsDir, "$clipId$TAKE_SUFFIX")
                val restored = clipId.isNotEmpty() &&
                    clipId !in knownClipIds &&
                    // One unreadable marker or one file the OS will not move
                    // must not stop the rest being put back.
                    runCatching { TakeChoice.reclaim(clipFile, File(takesDir, "$sourceId$TAKE_SUFFIX")) }
                        .getOrDefault(false)
                marker.delete()
                sourceId.takeIf { restored }
            }
            .toSet()

    /** The number of clips at which a take is being re-cut rather than finished with. */
    private const val KEPT_CLIP_COUNT = 2

    /** What a take's file is called, after the source video's id. */
    private const val TAKE_SUFFIX = ".mp4"
}
