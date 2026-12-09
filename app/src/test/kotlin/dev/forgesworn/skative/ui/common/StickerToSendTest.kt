package dev.forgesworn.skative.ui.common

import java.io.File
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [stickerToSend]: which file "Send sticker" hands over. Plain JVM, no
 * Android -- the choice only looks at whether each [File] exists on disk.
 */
class StickerToSendTest {

    @Test
    fun `prefers the sticker crop when it exists`() {
        val stickerFile = File.createTempFile("sticker", ".jpg").apply { writeBytes(byteArrayOf(1)) }
        val thumbFile = File.createTempFile("thumb", ".jpg").apply { writeBytes(byteArrayOf(1)) }

        assertEquals(stickerFile, stickerToSend(stickerFile, thumbFile))
    }

    @Test
    fun `falls back to the thumbnail when there is no sticker crop yet`() {
        val stickerFile = File.createTempFile("sticker", ".jpg").also { it.delete() }
        val thumbFile = File.createTempFile("thumb", ".jpg").apply { writeBytes(byteArrayOf(1)) }

        assertEquals(thumbFile, stickerToSend(stickerFile, thumbFile))
    }

    @Test
    fun `is null when neither file exists yet`() {
        val stickerFile = File.createTempFile("sticker", ".jpg").also { it.delete() }
        val thumbFile = File.createTempFile("thumb", ".jpg").also { it.delete() }

        assertNull(stickerToSend(stickerFile, thumbFile))
    }

    @Test
    fun `is null when both arguments are null`() {
        assertNull(stickerToSend(null, null))
    }
}
