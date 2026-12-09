package dev.forgesworn.skative.ui.player

import dev.forgesworn.skative.protocol.TrainChapter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Who the banner names, and when (§42). */
class TrainBannerTest {

    private val wire = listOf(
        TrainChapter(1_000, 4_000, "Ada", "ollie"),
        TrainChapter(3_500, 7_000, "Bo", "kickflip"),
        TrainChapter(8_000, 9_000, "Cass", "shuvit"),
    )

    @Test
    fun `the rider playing is named, and nobody during the lead-in or a gap`() {
        val chapters = TrainBanner.chapters(wire)
        assertEquals(emptyList(), TrainBanner.namesAt(0, chapters), "the lead-in")
        assertEquals(listOf("Ada"), TrainBanner.namesAt(1_000, chapters), "from the first frame of their part")
        assertEquals(listOf("Bo"), TrainBanner.namesAt(4_000, chapters), "half-open: Ada's part has ended")
        assertEquals(emptyList(), TrainBanner.namesAt(7_500, chapters), "between Bo and Cass")
        assertEquals(emptyList(), TrainBanner.namesAt(9_000, chapters), "after the last")
    }

    @Test
    fun `overlapping riders are both named, in the order they started`() {
        val chapters = TrainBanner.chapters(wire)
        assertEquals(listOf("Ada", "Bo"), TrainBanner.namesAt(3_700, chapters))
        assertEquals("Ada & Bo", TrainBanner.label(3_700, chapters))
        assertNull(TrainBanner.label(0, chapters))
    }

    @Test
    fun `the viewer's own segment is You, and only that one`() {
        val chapters = TrainBanner.chapters(wire, ownStartMs = 3_500, ownEndMs = 7_000)
        assertEquals(listOf(false, true, false), chapters.map { it.mine })
        assertEquals(listOf("Ada", "You"), TrainBanner.namesAt(3_700, chapters))
        assertEquals(listOf("You"), TrainBanner.namesAt(5_000, chapters))
    }

    @Test
    fun `a viewer with no segment in the train is nobody's You`() {
        assertTrue(TrainBanner.chapters(wire).none { it.mine })
        assertTrue(TrainBanner.chapters(wire, ownStartMs = 3_500, ownEndMs = 6_999).none { it.mine }, "exact span only")
    }

    @Test
    fun `two chapters with one name say it once`() {
        val chapters = TrainBanner.chapters(listOf(TrainChapter(0, 10, "Ada", "ollie"), TrainChapter(5, 15, "Ada", "kickflip")))
        assertEquals(listOf("Ada"), TrainBanner.namesAt(7, chapters))
    }

    @Test
    fun `the bar is the video's length once known, else the chapters'`() {
        val chapters = TrainBanner.chapters(wire)
        assertEquals(12_000, TrainBanner.barLengthMs(12_000, chapters))
        assertEquals(9_000, TrainBanner.barLengthMs(null, chapters))
        assertEquals(9_000, TrainBanner.barLengthMs(-1, chapters), "C.TIME_UNSET before the player knows")
    }
}
