package dev.forgesworn.skative.ui.common

import android.content.Context
import dev.forgesworn.skative.data.RiderStorage
import dev.forgesworn.skative.media.MediaStorage
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Check both allowed and excluded paths with the same Application. FileProvider
 * caches roots per authority, while Robolectric gives each test a new files
 * directory. Even a rejected request can populate the cache.
 */
@RunWith(RobolectricTestRunner::class)
// A plain Application, as in InstallOutcomeMemoryTest: SkativeApplication's
// onCreate builds the whole container, which mints an identity in the
// Android keystore, and a JVM sandbox has no keystore.
@Config(sdk = [34], application = android.app.Application::class)
class SendFileTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun `shares clips, parts and thumbnail fallbacks but refuses private directories`() {
        val clipsDir = context.getExternalFilesDir("clips") ?: File(context.filesDir, "clips")
        clipsDir.mkdirs()
        val clip = File(clipsDir, "abc123.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        assertTrue(sendFile(context, clip, "video/mp4", "Kickflip"))
        val partsDir = File(context.filesDir, "parts").apply { mkdirs() }
        val part = File(partsDir, "part-1.mp4").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        assertTrue(sendFile(context, part, "video/mp4"))

        val rider = RiderStorage(context, "a".repeat(64))
        val media = MediaStorage(rider)
        for (thumb in listOf(media.thumbFile("clip"), File(rider.privateMediaDir("thumbs"), "clip.jpg"))) {
            thumb.writeBytes(byteArrayOf(1))
            val fallback = checkNotNull(stickerToSend(media.stickerFile("clip"), thumb))
            assertTrue(sendFile(context, fallback, "image/jpeg"), thumb.path)
        }
        assertFalse(sendFile(context, media.takeFile("clip"), "video/mp4"))
        assertFalse(sendFile(context, File(media.stagingDir, "manifest.json"), "application/json"))

        val outside = File(context.filesDir, "not-exposed.mp4").apply { writeBytes(byteArrayOf(1)) }

        assertFalse(sendFile(context, outside, "video/mp4", null))
    }
}
