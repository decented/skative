package dev.forgesworn.skative.ui.player

import android.content.pm.ActivityInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A player opened from a player (navigation overhaul review, P2-1): the
 * orientation and the bars are asked for by the first player on screen and
 * put back by the last one to leave, never by one leaving while another is up.
 */
class PlayerScreenHoldTest {

    private val portrait = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT

    @Test
    fun `push A, push B, pop B, pop A puts back what A found, once, at the end`() {
        val hold = PlayerScreenHold()
        assertTrue(hold.enter(portrait), "A is the first: it asks")
        assertFalse(hold.enter(PlayerOrientation.WHILE_PLAYING), "B finds A's request and asks nothing")
        assertNull(hold.leave(), "B leaves while A is still there")
        assertTrue(hold.held)
        assertEquals(portrait, hold.leave(), "A was the last")
        assertFalse(hold.held)
    }

    @Test
    fun `the crossfade's order -- the new player enters before the old one is disposed -- restores nothing midway`() {
        val hold = PlayerScreenHold()
        hold.enter(portrait) // A
        // "N more of this trick": B is composed, then A is disposed.
        assertFalse(hold.enter(PlayerOrientation.WHILE_PLAYING))
        assertNull(hold.leave(), "A's dispose with B on screen")
        // Back: A is composed again, then B is disposed.
        assertFalse(hold.enter(PlayerOrientation.WHILE_PLAYING))
        assertNull(hold.leave(), "B's dispose with A on screen")
        // Back again, out of the players.
        assertEquals(portrait, hold.leave())
    }

    @Test
    fun `a lone player puts back the app's own setting, never its own request`() {
        val unspecified = PlayerScreenHold()
        unspecified.enter(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, unspecified.leave())

        // Whatever left the sensor request behind, it is not put back.
        val stale = PlayerScreenHold()
        stale.enter(PlayerOrientation.WHILE_PLAYING)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, stale.leave())
    }

    @Test
    fun `a leave with nobody on screen does nothing, and the next player starts afresh`() {
        val hold = PlayerScreenHold()
        assertNull(hold.leave())
        assertTrue(hold.enter(portrait))
        assertEquals(portrait, hold.leave())
        assertTrue(hold.enter(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE), "a new first player saves anew")
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, hold.leave())
    }
}
