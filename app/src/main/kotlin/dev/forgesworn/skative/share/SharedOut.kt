package dev.forgesworn.skative.share

import android.content.Context
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Where things Skative makes to hand to another app are written: `cacheDir/shared-out/`
 * (exposed through the FileProvider as `shared_out`, see `res/xml/file_paths.xml`).
 *
 * It is a cache, so the OS can reclaim it; and each time something new is written
 * anything older than a day is deleted, so a rider who shares a lot does not fill the phone.
 */
object SharedOut {

    const val DIRECTORY = "shared-out"
    const val MAX_AGE_MS = 24 * 60 * 60 * 1000L

    /** The directory under [cacheDir], made if need be. */
    fun directory(cacheDir: File): File = File(cacheDir, DIRECTORY).also { it.mkdirs() }

    /**
     * The file to write [name] into: first clears out what has gone stale, then
     * returns a path that is free (the file itself is the caller's to write). When [name] is
     * taken, see [uniqueFile]: a file already shared is never overwritten or deleted, because
     * the app it went to may still be reading it.
     */
    fun fileFor(context: Context, name: String, now: Long = System.currentTimeMillis()): File {
        val dir = directory(context.cacheDir)
        prune(dir, now)
        return uniqueFile(dir, name)
    }

    /**
     * `dir/name`, or when that exists `name-2`, `name-3`, ... with the number before the
     * extension (`part-20261004-1530-2.mp4`), the first one that does not.
     */
    fun uniqueFile(dir: File, name: String): File {
        val first = File(dir, name)
        if (!first.exists()) return first
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""
        var n = 2
        while (true) {
            val candidate = File(dir, "$stem-$n$extension")
            if (!candidate.exists()) return candidate
            n++
        }
    }

    /** Deletes files under [dir], at any depth, last modified more than [maxAgeMs] before [now]; empties out folders left bare. Returns how many files went. */
    fun prune(dir: File, now: Long, maxAgeMs: Long = MAX_AGE_MS): Int {
        var removed = 0
        dir.listFiles().orEmpty().forEach { child ->
            if (child.isDirectory) {
                removed += prune(child, now, maxAgeMs)
                if (child.listFiles().isNullOrEmpty()) child.delete()
            } else if (now - child.lastModified() > maxAgeMs && child.delete()) {
                removed++
            }
        }
        return removed
    }
}

/** The words and names around a share, kept pure so they can be tested. */
object ShareNames {

    private val stamp: DateTimeFormatter = DateTimeFormatter.BASIC_ISO_DATE // yyyyMMdd

    /** `skate-bag-20261004.pdf` */
    fun bagFile(sportId: String, date: LocalDate, extension: String): String =
        "$sportId-bag-${date.format(stamp)}.$extension"

    private val minute: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")

    /** `part-20261004-1530.mp4` (§37a.1). */
    fun partFile(at: LocalDateTime): String = "part-${at.format(minute)}.mp4"

    /** `line-20261004-1530.mp4`: a line's whole take (§25o, §35 session 12). */
    fun lineFile(at: LocalDateTime): String = "line-${at.format(minute)}.mp4"

    /** The rider's name for the header: their profile name, else the My Signet persona's, else none. */
    fun riderName(displayName: String?, personaName: String?): String? =
        displayName?.trim()?.takeIf { it.isNotEmpty() } ?: personaName?.trim()?.takeIf { it.isNotEmpty() }
}
