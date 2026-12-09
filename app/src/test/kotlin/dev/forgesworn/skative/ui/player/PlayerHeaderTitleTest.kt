package dev.forgesworn.skative.ui.player

import dev.forgesworn.skative.ui.feed.FeedShelves
import kotlin.test.Test
import kotlin.test.assertEquals

/** The header never prints a covered clip's own text (navigation overhaul review, P2-2). */
class PlayerHeaderTitleTest {

    private val hidden = "Reported clip"

    @Test
    fun `the one-clip shelf says the hidden title while its clip is covered`() {
        assertEquals(hidden, PlayerHeaderTitle.of(FeedShelves.SINGLE, "Clip", "something abusive", covered = true, hiddenTitle = hidden))
        assertEquals("Clip", PlayerHeaderTitle.of(FeedShelves.SINGLE, "Clip", "something abusive", covered = false, hiddenTitle = hidden))
    }

    @Test
    fun `a row named with the covered clip's text is hidden too`() {
        assertEquals(hidden, PlayerHeaderTitle.of("row", "Something Abusive", "something abusive ", covered = true, hiddenTitle = hidden))
    }

    @Test
    fun `a day or a trick row keeps its name over a covered clip`() {
        assertEquals("Yesterday", PlayerHeaderTitle.of("day:2026-10-08", "Yesterday", "Kickflip", covered = true, hiddenTitle = hidden))
        assertEquals("Yesterday", PlayerHeaderTitle.of("day:2026-10-08", "Yesterday", "", covered = true, hiddenTitle = hidden))
        assertEquals("Yesterday", PlayerHeaderTitle.of("day:2026-10-08", "Yesterday", null, covered = true, hiddenTitle = hidden))
    }
}
