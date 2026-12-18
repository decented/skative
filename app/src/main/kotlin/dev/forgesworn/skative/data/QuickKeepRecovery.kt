package dev.forgesworn.skative.data

import android.net.Uri
import android.os.Build
import android.util.Log
import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.media.roll.QuickKeep
import dev.forgesworn.skative.media.roll.RollLibrary
import dev.forgesworn.skative.media.roll.RollWriter
import kotlinx.coroutines.CancellationException

/**
 * Acts on every [QuickKeep] note in `takes` (decisions-v0.2 §38c): a
 * stale one goes, one this process wrote waits for its own write, and a
 * take the rider kept with no row naming it is registered into To sort.
 * One note that will not read or one file that will not register must
 * not stop the rest.
 */
internal suspend fun recoverQuickKeeps(
    mediaStorage: MediaStorage,
    database: SkativeDatabase,
    rollLibrary: RollLibrary,
    scrapbook: ScrapbookRepository,
    startedAtMillis: Long,
) {
    mediaStorage.quickKeepMarkers().forEach { marker ->
        val sourceId = marker.name.removeSuffix(QuickKeep.MARKER_SUFFIX)
        val take = mediaStorage.takeFile(sourceId)
        val note = QuickKeep.read(marker)
            ?: QuickKeep.Note(QuickKeep.UNKNOWN_ROLL, take.lastModified(), writer = null)
        val hasRow = runCatching { database.sourceVideoDao().byId(sourceId) != null }
            .getOrElse { failure ->
                if (failure is CancellationException) throw failure
                Log.w("SkativeContainer", "Could not check a quick keep. Retrying next launch.")
                return@forEach
            }
        runCatching {
            val recovery = QuickKeep.recoveryOf(
                hasRow = hasRow,
                hasTake = take.isFile,
                noteModifiedAt = marker.lastModified(),
                processStartedAt = startedAtMillis,
                writer = note.writer,
            )
            when (recovery) {
                QuickKeep.Recovery.DROP -> marker.delete()
                QuickKeep.Recovery.WAIT -> Unit
                QuickKeep.Recovery.REGISTER -> {
                    val source = rollLibrary.register(
                        written = RollWriter.Written(
                            uri = Uri.fromFile(take),
                            displayName = take.name,
                            durationMs = 0L,
                            width = 0,
                            height = 0,
                        ),
                        keptAtMillis = note.keptAtMillis,
                        deviceMake = Build.MANUFACTURER,
                        deviceModel = Build.MODEL,
                        origin = SourceOrigin.ROLL,
                        id = sourceId,
                    )
                    scrapbook.saveQuickKeep(source, note.rollId)
                    marker.delete()
                }
            }
        }.onFailure { failure ->
            if (failure is CancellationException) throw failure
            Log.w("SkativeContainer", "Could not register a quick keep (${failure.javaClass.simpleName})")
            // Counted, and let go only when the take will not decode
            // either, on enough launches that it is not one bad moment.
            runCatching {
                val retry = QuickKeep.afterFailure(note, takeDecodes = rollLibrary.decodes(take))
                when {
                    retry == null -> marker.delete()
                    retry != note -> QuickKeep.write(marker, retry)
                    else -> Unit
                }
            }
        }
    }
}
