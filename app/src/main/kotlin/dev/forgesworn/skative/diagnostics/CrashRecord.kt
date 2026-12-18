package dev.forgesworn.skative.diagnostics

import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * The shape of `filesDir/crash/last-crash.txt`, the one file a crash leaves
 * behind for the owner to read.
 *
 * Dogfooding now happens on a phone that isn't on adb (docs/decisions-v0.2),
 * so a crash with no trace reachable from a computer is a bug nobody can act
 * on -- the owner's only way to get the trace off the device is to open
 * Settings and copy it out by hand. [format] and [parse] are pure so the
 * file's shape can be checked without an Android runtime; the actual write
 * lives in `SkativeApplication`'s uncaught-exception handler.
 */
object CrashRecord {

    /** The device and build facts worth knowing alongside a stack trace. */
    data class DeviceInfo(
        val versionName: String,
        val versionCode: Long,
        val manufacturer: String,
        val model: String,
        val androidRelease: String,
        val sdkInt: Int,
    )

    /** What the Settings row needs without reading the whole file. */
    data class Summary(val time: Instant?, val firstLine: String)

    /**
     * One header block, a blank line, then the full trace -- the blank line
     * is what [parse] uses to find where the trace starts, so it must stay
     * the only blank line ahead of it.
     */
    fun format(
        time: Instant,
        device: DeviceInfo,
        threadName: String,
        throwable: Throwable,
    ): String = buildString {
        appendLine(time.toString())
        appendLine("Skative ${device.versionName} (${device.versionCode})")
        appendLine("${device.manufacturer} ${device.model}, Android ${device.androidRelease} (SDK ${device.sdkInt})")
        appendLine("Thread: " + threadName.replace('\n', ' ').replace('\r', ' '))
        appendLine()
        append(throwable.stackTraceToString())
    }.let(LogScrub::scrub)

    /**
     * The timestamp from the header line and the first line of the trace
     * (the outermost exception's `toString()`, before any "Caused by:").
     * Never throws: a header that fails to parse just yields a null time.
     */
    fun parse(text: String): Summary {
        val lines = text.lines()
        val time = lines.firstOrNull()?.let(::parseInstantOrNull)
        val blankIndex = lines.indexOfFirst { it.isBlank() }
        val traceStart = if (blankIndex >= 0) blankIndex + 1 else 0
        return Summary(time = time, firstLine = lines.getOrNull(traceStart).orEmpty())
    }

    private fun parseInstantOrNull(text: String): Instant? = try {
        Instant.parse(text)
    } catch (_: DateTimeParseException) {
        null
    }
}
