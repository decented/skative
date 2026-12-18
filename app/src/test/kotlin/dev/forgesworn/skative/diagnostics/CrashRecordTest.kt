package dev.forgesworn.skative.diagnostics

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrashRecordTest {

    private val device = CrashRecord.DeviceInfo(
        versionName = "0.2.0",
        versionCode = 2,
        manufacturer = "Google",
        model = "Pixel 8",
        androidRelease = "15",
        sdkInt = 35,
    )

    @Test
    fun `the saved trace scrubs the thread, nested causes and suppressed exceptions`() {
        val cause = IllegalStateException("bunker://signer?secret=pairing-value")
        val outer = RuntimeException("wss://user:password@relay.example/?token=private", cause)
        outer.addSuppressed(IllegalArgumentException("content://media/private-clip"))
        val text = CrashRecord.format(Instant.EPOCH, device, "connect 192.168.1.7\n\nworker", outer)

        assertEquals("java.lang.RuntimeException: wss://relay.example/", CrashRecord.parse(text).firstLine)
        assertTrue("Caused by: java.lang.IllegalStateException" in text)
        assertTrue("Suppressed: java.lang.IllegalArgumentException" in text)
        for (value in listOf("password", "private-clip", "token=private", "pairing-value", "192.168.1.7")) {
            assertFalse(value in text)
        }
        assertEquals(text, LogScrub.scrub(text))
    }

    @Test
    fun `round-trips the time and the first line of a plain exception`() {
        val time = Instant.parse("2026-09-07T23:14:05.123Z")
        val throwable = RuntimeException("socket closed mid-write")

        val text = CrashRecord.format(time, device, "main", throwable)
        val parsed = CrashRecord.parse(text)

        assertEquals(time, parsed.time)
        assertEquals(throwable.toString(), parsed.firstLine)
    }

    @Test
    fun `first line names the outer exception, not the cause, when there is a cause chain`() {
        val time = Instant.parse("2026-09-07T23:14:05Z")
        val cause = IllegalStateException("relay pool already closed")
        val outer = RuntimeException("failed to publish", cause)

        val text = CrashRecord.format(time, device, "OutboxWorker", outer)
        val parsed = CrashRecord.parse(text)

        assertEquals(outer.toString(), parsed.firstLine)
        assertEquals("Caused by: ${cause}", text.lines().first { it.startsWith("Caused by:") })
    }

    @Test
    fun `first line is just the class name when the exception has no message`() {
        val time = Instant.parse("2026-09-07T23:14:05Z")
        val throwable = IllegalStateException()

        val text = CrashRecord.format(time, device, "main", throwable)
        val parsed = CrashRecord.parse(text)

        assertEquals("java.lang.IllegalStateException", parsed.firstLine)
        assertEquals(throwable.toString(), parsed.firstLine)
    }

    @Test
    fun `format carries the device and build facts in the header`() {
        val time = Instant.parse("2026-09-07T23:14:05Z")
        val text = CrashRecord.format(time, device, "main", RuntimeException("boom"))

        assertEquals(
            listOf(
                "2026-09-07T23:14:05Z",
                "Skative 0.2.0 (2)",
                "Google Pixel 8, Android 15 (SDK 35)",
                "Thread: main",
                "",
            ),
            text.lines().take(5),
        )
    }

    @Test
    fun `parse of text with no blank line still returns a summary instead of throwing`() {
        val parsed = CrashRecord.parse("not a crash file at all")
        assertNull(parsed.time)
        assertEquals("not a crash file at all", parsed.firstLine)
    }
}
