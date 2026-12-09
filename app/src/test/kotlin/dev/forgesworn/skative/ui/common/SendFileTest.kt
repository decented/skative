package dev.forgesworn.skative.ui.common

import android.content.Context
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [sendFile]: "Send clip"/"Send sticker" hand a file to another app through
 * the FileProvider -- never Skative's own upload path (decisions-v0.2,
 * marketing-v0.1 §2). The one thing worth a test off a real device is the
 * boundary `file_paths.xml` draws: a file under the exposed `clips`
 * directory goes out, one outside every exposed directory does not crash the
 * sheet, it just says no.
 *
 * One positive case only, not one per exposed directory: androidx's
 * `FileProvider` caches the roots it resolved for an authority in a static
 * field the first time `getUriForFile` runs, and Robolectric hands each test
 * method a fresh `Application` (so a fresh external-files root) -- a second
 * positive case in the same class would be checked against the *first*
 * test's now-stale root and fail for a reason that has nothing to do with
 * [sendFile]. The negative case is unaffected: whichever root is cached,
 * `not-exposed.mp4` sits under neither.
 */
@RunWith(RobolectricTestRunner::class)
// A plain Application, as in InstallOutcomeMemoryTest: SkativeApplication's
// onCreate builds the whole container, which mints an identity in the
// Android keystore, and a JVM sandbox has no keystore.
@Config(sdk = [34], application = android.app.Application::class)
class SendFileTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun `sends a clip file that lives under the exposed clips directory`() {
        val clipsDir = context.getExternalFilesDir("clips") ?: File(context.filesDir, "clips")
        clipsDir.mkdirs()
        val clip = File(clipsDir, "abc123.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        assertTrue(sendFile(context, clip, "video/mp4", "Kickflip"))
        // Both positive cases use this same Application, matching FileProvider's cached roots.
        val partsDir = File(context.filesDir, "parts").apply { mkdirs() }
        val part = File(partsDir, "part-1.mp4").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        assertTrue(sendFile(context, part, "video/mp4"))
    }

    @Test
    fun `refuses a file that is not under any exposed directory`() {
        val outside = File(context.filesDir, "not-exposed.mp4").apply { writeBytes(byteArrayOf(1)) }

        assertFalse(sendFile(context, outside, "video/mp4", null))
    }
}
