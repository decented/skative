package dev.forgesworn.skative.social

import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.toHex
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What accepting an offer is allowed to leave on disk (decisions-v0.2 §15).
 *
 * The same rule [dev.forgesworn.skative.data.RemoteClipCache] keeps, applied
 * to the other place that decrypts a friend's blob: half a plaintext at the
 * name the scrapbook looks under is a clip that plays as a broken file for
 * ever after -- and for the sticker, whose decrypt sits inside a `runCatching`
 * so the accept carries on regardless, it is a corrupt half-JPEG worn as the
 * new clip's face.
 */
class OfferDecryptTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val key = ByteArray(32) { it.toByte() }
    private val keyHex = key.toHex()
    private val plaintext = "a kickflip, filmed by somebody else".repeat(64).toByteArray()

    private fun ciphertext(name: String = "offer.blob"): File =
        temp.newFile(name).apply { writeBytes(ClipCrypto.encrypt(plaintext, key)) }

    @Test
    fun `a whole decrypt lands at the name the scrapbook looks under`() = runTest {
        val destination = File(temp.root, "clips/clip-1.mp4")

        decryptTo(ciphertext(), destination, keyHex)

        assertTrue(destination.exists())
        assertContentEquals(plaintext, destination.readBytes())
    }

    @Test
    fun `nothing is left behind once the decrypt has finished`() = runTest {
        val destination = File(temp.root, "clips/clip-1.mp4")

        decryptTo(ciphertext(), destination, keyHex)

        assertFalse(
            File(destination.parentFile, destination.name + BlossomClient.PART_SUFFIX).exists(),
            "the partial is renamed into place, not copied out of",
        )
    }

    @Test
    fun `a truncated ciphertext leaves no half a clip at the real name`() = runTest {
        val whole = ciphertext()
        val truncated = temp.newFile("truncated.blob")
        truncated.writeBytes(whole.readBytes().copyOfRange(0, whole.readBytes().size / 2))
        val destination = File(temp.root, "clips/clip-2.mp4")

        assertFailsWith<Throwable> { decryptTo(truncated, destination, keyHex) }

        assertFalse(destination.exists(), "a clip that plays as a broken file for ever after")
        assertFalse(File(destination.parentFile, destination.name + BlossomClient.PART_SUFFIX).exists())
    }

    @Test
    fun `a key that does not fit leaves no half a sticker at the real name`() = runTest {
        // The path that actually bit: the sticker decrypt is inside a
        // `runCatching`, so the accept carried on and wrote a clip row naming
        // a file that was half a JPEG.
        val sticker = File(temp.root, "stickers/clip-3.jpg")
        val wrongKey = ByteArray(32) { (it + 1).toByte() }.toHex()

        assertFailsWith<Throwable> { decryptTo(ciphertext(), sticker, wrongKey) }

        assertFalse(sticker.exists())
        assertFalse(File(sticker.parentFile, sticker.name + BlossomClient.PART_SUFFIX).exists())
    }

    @Test
    fun `a failed decrypt does not take the file that was already there`() = runTest {
        // A retry of an accept that half-worked must not be worse than not
        // retrying: the sticker in the scrapbook stays until a whole one is
        // ready to take its place.
        val destination = File(temp.root, "clips/clip-4.mp4").apply {
            parentFile?.mkdirs()
            writeText("the sticker that is already good")
        }

        assertFailsWith<Throwable> { decryptTo(ciphertext(), destination, ByteArray(32).toHex()) }

        assertTrue(destination.exists())
        assertEquals("the sticker that is already good", destination.readText())
    }
}
