package dev.forgesworn.skative.media.roll

import android.util.Log
import android.view.Surface
import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.core.SourceVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * The roll, as a screen needs it: a camera that buffers and a Keep that
 * writes (decisions-v0.2 §16).
 *
 * An interface because the two things the screen's view model actually
 * decides -- what order a restart happens in, and whose scope a Keep finishes
 * on -- are worth a test, and neither of them needs a camera. The pixels stay
 * on the other side of it, in [DeviceRollSession].
 */
interface RollSession {

    /** True while frames are going into the ring. */
    val isRolling: Boolean

    /**
     * What the encoder is *actually* running at.
     *
     * Not always what the chip says: the stored preference arrives from
     * DataStore after the surface does, so a roll can start at the default and
     * the picker catch up a moment later.
     */
    val quality: RollQuality

    /** Whether the roll that is running has a microphone on it. */
    val recordingAudio: Boolean

    /** Whether there is somewhere to draw the preview. */
    val hasPreview: Boolean

    /**
     * Why the camera went away while rolling, or null while it has not: a
     * disconnect or an error after the open, which nothing else reports.
     */
    val cameraLost: String? get() = null

    /** The surface the camera draws the preview into; null when it has gone. */
    fun attachPreview(preview: Surface?)

    suspend fun start(quality: RollQuality, windowSeconds: Int, withAudio: Boolean, surfaceRotation: Int)

    suspend fun stop()

    fun setWindow(windowSeconds: Int)

    fun setSurfaceRotation(surfaceRotation: Int)

    /**
     * Zooms the live capture to [ratio] (§25j), returning the value that will
     * be requested, after clamping to the range the camera reported -- the
     * screen's label follows that rather than what it asked for.
     */
    fun setZoom(ratio: Float): Float

    /**
     * Writes the last [windowSeconds] out -- into the app's own takes
     * directory (§25m), or into the gallery for §19's live move -- and records
     * what it wrote, throwing when there is nothing buffered yet.
     *
     * [quickKeepRoll] is §38's **Keep & roll on**: the roll the take was kept
     * in, recorded with its row so To sort can find it. Null for every other
     * Keep.
     */
    suspend fun keep(windowSeconds: Int, keptAtMillis: Long, quickKeepRoll: String? = null): SourceVideo

    /**
     * Takes the last [windowSeconds] out of the ring *now*, and leaves the
     * writing for later (§38a).
     *
     * A second tap while the first take is still writing is queued rather
     * than refused, and a queued Keep must still be the seconds before *its*
     * tap: a rider who landed it twice in quick succession wants both lands,
     * not the second one and whatever followed it. The ring only hands out
     * references, so holding one costs no copy.
     *
     * The default holds nothing and asks for the footage when it is written,
     * which is right for a session with no ring of its own to snapshot.
     */
    fun hold(windowSeconds: Int): HeldTake = HeldTake { keptAtMillis, quickKeepRoll ->
        keep(windowSeconds, keptAtMillis, quickKeepRoll)
    }
}

/** A Keep's footage, taken at the tap and written when its turn comes ([RollSession.hold]). */
fun interface HeldTake {
    suspend fun write(keptAtMillis: Long, quickKeepRoll: String?): SourceVideo
}

/**
 * The real one: [RollRecorder]'s camera, [RollWriter]'s file and
 * [RollLibrary]'s row, in the order a Keep needs them.
 *
 * [record] rather than a repository, because nothing else here knows the data
 * layer exists and a roll is not the place to teach it.
 */
class DeviceRollSession(
    private val recorder: RollRecorder,
    private val writer: RollWriter,
    private val library: RollLibrary,
    /** §16: a roll's device is this phone, and this phone is not a mystery. */
    private val deviceMake: String?,
    private val deviceModel: String?,
    /**
     * Writes the row. The second argument is §38's quick-keep roll, null for
     * an ordinary Keep, so the row and its place in To sort are one write.
     * Returns the row actually recorded: for a quick keep whose bytes are
     * already in the scrapbook, the row that holds them.
     */
    private val record: suspend (SourceVideo, String?) -> SourceVideo,
    /**
     * What a Keep from this session is: a roll off the ring (§16), or a game
     * of SKATE's live move (§19). Both are the same camera and the same ring;
     * the origin is what the claim's source video says about how it came to
     * exist.
     */
    private val origin: String = SourceOrigin.ROLL,
    /**
     * Where a Keep's file goes (§25m): the app's own takes directory, or the
     * rider's gallery when this is null.
     *
     * A lambda rather than a [File], because the directory is created when it
     * is asked for and a session is built long before the first Keep. Null is
     * §19's live move, which is sent the moment it stops and is the rider's
     * own footage in their own gallery from the start -- §25m is about the
     * take nobody has decided about yet.
     */
    private val takesDir: (() -> File)? = null,
) : RollSession {

    /**
     * Read on the camera scope and written on the main thread, so volatile for
     * the same reason the recorder's own session field is.
     */
    @Volatile
    private var preview: Surface? = null

    override val isRolling: Boolean get() = recorder.isRolling

    override val quality: RollQuality get() = recorder.quality

    override val recordingAudio: Boolean get() = recorder.recordingAudio

    override val hasPreview: Boolean get() = preview != null

    override val cameraLost: String? get() = recorder.cameraLost

    override fun attachPreview(preview: Surface?) {
        this.preview = preview
    }

    override suspend fun start(quality: RollQuality, windowSeconds: Int, withAudio: Boolean, surfaceRotation: Int) {
        val surface = preview ?: error("the preview surface has gone")
        recorder.start(
            preview = surface,
            quality = quality,
            windowSeconds = windowSeconds,
            withAudio = withAudio,
            surfaceRotation = surfaceRotation,
        )
    }

    override suspend fun stop() = recorder.stop()

    override fun setWindow(windowSeconds: Int) = recorder.setWindow(windowSeconds)

    override fun setSurfaceRotation(surfaceRotation: Int) = recorder.setSurfaceRotation(surfaceRotation)

    override fun setZoom(ratio: Float): Float = recorder.setZoom(ratio)

    override suspend fun keep(windowSeconds: Int, keptAtMillis: Long, quickKeepRoll: String?): SourceVideo =
        hold(windowSeconds).write(keptAtMillis, quickKeepRoll)

    override fun hold(windowSeconds: Int): HeldTake {
        val kept = recorder.keep(windowSeconds) ?: error("nothing buffered yet -- give it a second")
        return HeldTake { keptAtMillis, quickKeepRoll -> write(kept, keptAtMillis, quickKeepRoll) }
    }

    private suspend fun write(kept: RollRecorder.Kept, keptAtMillis: Long, quickKeepRoll: String?): SourceVideo {
        // Minted before the write so the take's file can be named after the
        // row it is about to become (§25m): that name is how the sweep knows
        // which clips and which trains are cut from which take.
        val id = UUID.randomUUID().toString()
        val takes = takesDir
        if (takes == null) {
            val written = writer.write(kept, keptAtMillis)
            val source = library.register(written, keptAtMillis, deviceMake, deviceModel, origin, id)
            return record(source, null)
        }
        val dir = takes()
        val take = File(dir, "$id.mp4")
        // §38c: the note goes down before the file does. From here until the
        // row is written, it is the only thing that says this take is one the
        // rider meant to come back to -- see QuickKeep.
        //
        // A note that cannot be written (a full disk, say) does not cost the
        // take: it is written without one, and only the narrow window
        // between file and row goes unguarded.
        val marker = quickKeepRoll?.let { roll ->
            val note = QuickKeep.markerFor(dir, id)
            runCatching { withContext(Dispatchers.IO) { QuickKeep.write(note, QuickKeep.Note(roll, keptAtMillis)) } }
                .onFailure { Log.w(TAG, "no note for quick keep $id; keeping it without one", it) }
                .map { note }
                .getOrNull()
        }
        try {
            val written = writer.writeTake(kept, take)
            val source = library.register(written, keptAtMillis, deviceMake, deviceModel, origin, id)
            val recorded = record(source, quickKeepRoll)
            withContext(Dispatchers.IO) {
                marker?.delete()
                // The same bytes as a take already kept (review 2026-09-23):
                // the clip flow finds sources by sha256, so a second row
                // would be one To sort lists and tagging could never clear.
                // The file is the duplicate; the row that holds it stands.
                if (recorded.id != source.id) take.delete()
            }
            return recorded
        } catch (failure: Throwable) {
            // No file is no footage, and a note about nothing only waits for
            // a launch to throw it away. A file with no row is exactly what
            // the note is for: it stays, and the next launch registers it.
            if (marker != null && !take.isFile) withContext(NonCancellable + Dispatchers.IO) { marker.delete() }
            throw failure
        }
    }
}

private const val TAG = "RollSession"
