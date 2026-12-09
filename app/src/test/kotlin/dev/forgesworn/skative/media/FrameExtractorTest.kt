package dev.forgesworn.skative.media

import android.app.Application
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How often the sticker step opens the video file.
 *
 * The field report of 2026-09-10 -- "you move it, or change the zoom or the
 * frame, and then it jumps after you've done it" -- is partly this: every
 * preview frame used to construct a MediaMetadataRetriever, set its data
 * source and release it, which on a `content://` URI is a resolver round trip
 * and a fresh parse of the container per frame. A session opens the file once
 * and answers from it.
 *
 * The retriever is counted through the factory [FrameExtractor] is built with,
 * which is the seam: no frame comes back (Robolectric's retriever has no video
 * to decode) and none is needed -- the number under test is how many files
 * were opened, and whether the handle is given back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FrameExtractorTest {

    private val source: Uri = Uri.fromFile(File("/videos/kickflip.mp4"))

    private var opened = 0

    @Volatile
    private var released = 0

    /** Set if a frame was ever asked for after the retriever was released. */
    @Volatile
    private var usedAfterRelease = false

    /** Held open while a decode is parked inside [CountingRetriever], for the close-mid-decode test. */
    private val decodeStarted = CountDownLatch(1)
    private val decodeMayFinish = CountDownLatch(1)

    @Volatile
    private var parkInsideDecode = false

    @Volatile
    private var releasedWhileDecoding = -1

    /**
     * Counts, and nothing else: `release` deliberately does not call up to the
     * real one, so this test is about the extractor's bookkeeping rather than
     * about Robolectric's.
     */
    private inner class CountingRetriever : MediaMetadataRetriever() {

        override fun getScaledFrameAtTime(timeUs: Long, option: Int, width: Int, height: Int): Bitmap? {
            if (released > 0) usedAfterRelease = true
            if (parkInsideDecode) {
                decodeStarted.countDown()
                decodeMayFinish.await(5, TimeUnit.SECONDS)
                releasedWhileDecoding = released
            }
            return null
        }

        override fun release() {
            released++
        }
    }

    private fun extractor() = FrameExtractor(context = null) {
        opened++
        CountingRetriever()
    }

    @Test
    fun `two frames from one session open the file once`() = runTest {
        val session = extractor().openSession(source)

        session.frameAt(1_000)
        session.frameAt(2_000)

        assertEquals(1, opened, "a session opens the file once, however many frames it is asked for")
        assertEquals(0, released, "and holds it until it is closed")
    }

    @Test
    fun `a session that is never asked for a frame never opens the file`() {
        extractor().openSession(source)

        assertEquals(0, opened, "opening a session for a step the rider never reaches costs nothing")
    }

    @Test
    fun `the filmstrip comes out of the same open file`() = runTest {
        val session = extractor().openSession(source)

        session.frameAt(1_000)
        session.filmstrip(startMs = 0, endMs = 8_000, frames = 12)

        assertEquals(1, opened, "twelve filmstrip cells and a preview frame are one open between them")
    }

    @Test
    fun `closing a session gives the file back`() = runTest {
        val session = extractor().openSession(source)
        session.frameAt(1_000)

        session.close()

        assertEquals(1, released, "the step closed, so the handle went with it")
    }

    @Test
    fun `a closed session decodes nothing and opens nothing`() = runTest {
        val session = extractor().openSession(source)
        session.frameAt(1_000)
        session.close()

        assertNull(session.frameAt(2_000), "a decode that lands after its screen has gone answers nothing")
        assertEquals(emptyList(), session.filmstrip(startMs = 0, endMs = 8_000))
        session.close()

        assertEquals(1, opened, "and does not re-open the file behind the screen's back")
        assertEquals(1, released, "closing twice over is still one handle given back")
        assertFalse(usedAfterRelease, "and nothing reaches the retriever once it has gone back")
    }

    /**
     * The ordering that would leak or crash if [FrameSession] got it wrong:
     * the step closes while a decode is still inside the retriever.
     */
    @Test
    fun `closing while a decode is running releases once, and only after it`() = runTest {
        parkInsideDecode = true
        val session = extractor().openSession(source)
        val decode = launch(Dispatchers.IO) { session.frameAt(1_000) }
        assertTrue(decodeStarted.await(5, TimeUnit.SECONDS), "the decode should have reached the retriever")

        session.close()
        assertEquals(0, released, "the decode still has the retriever, so close cannot take it")

        decodeMayFinish.countDown()
        decode.join()

        assertEquals(0, releasedWhileDecoding, "the retriever must not be released under a running decode")
        assertEquals(1, released, "the decode hands it back on its way out")
        assertFalse(usedAfterRelease)
        assertEquals(1, opened)

        // And the handle is not handed back a second time by the close that
        // could not take it.
        session.close()
        assertEquals(1, released)
    }

    @Test
    fun `closing a session that was never used releases nothing`() {
        extractor().openSession(source).close()

        assertEquals(0, opened)
        assertEquals(0, released)
    }

    @Test
    fun `a one-shot frame still opens and releases per call`() = runTest {
        val extractor = extractor()

        extractor.frameAt(source, 1_000)
        extractor.frameAt(source, 2_000)

        assertEquals(2, opened, "the one-shot API is unchanged for callers that want one frame")
        assertEquals(2, released, "and holds no file open afterwards")
    }
}
