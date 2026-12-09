package dev.forgesworn.skative.ui.events

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Whether the events map follows the timeline (decisions-v0.2 §18d).
 *
 * The gap this closes is a rider pressing play and watching the days run past
 * over an empty county. The gap it must not *open* is a camera that fights
 * them: they pan to look at something, the timeline steps, and the map takes
 * it away again. One rule holds both: move only when there is nothing to see.
 */
class TimelineCameraTest {

    /** Roughly Manchester, and a box a couple of miles across around it. */
    private val manchester = MapPoint(53.48, -2.24)
    private val overManchester = MapViewport(south = 53.44, west = -2.30, north = 53.52, east = -2.18)

    private val leeds = MapPoint(53.80, -1.55)
    private val brighton = MapPoint(50.82, -0.14)
    private val inverness = MapPoint(57.48, -4.22)

    @Test
    fun `a pin already on screen leaves the camera alone`() {
        assertEquals(CameraMove.Stay, TimelineCamera.decide(overManchester, listOf(manchester)))
    }

    @Test
    fun `one pin on screen among several off it is still enough to stay put`() {
        assertEquals(
            CameraMove.Stay,
            TimelineCamera.decide(overManchester, listOf(brighton, manchester, leeds)),
        )
    }

    @Test
    fun `a day with nothing on it moves nothing`() {
        assertEquals(CameraMove.Stay, TimelineCamera.decide(overManchester, emptyList()))
    }

    /**
     * Before the renderer has reported a viewport there is nothing to compare
     * against, and moving on a guess in the first frame the rider sees is
     * worse than the opening frame the screen already chose.
     */
    @Test
    fun `a camera that has not reported yet is left where the screen opened it`() {
        assertEquals(CameraMove.Stay, TimelineCamera.decide(null, listOf(brighton)))
    }

    @Test
    fun `nothing on screen fits the window's pins`() {
        val move = TimelineCamera.decide(overManchester, listOf(leeds, brighton))

        assertTrue(move is CameraMove.Fit, "the camera has to go somewhere: nothing is on screen")
        assertTrue(move.south < brighton.latitude, "the box has to contain the southern pin")
        assertTrue(move.north > leeds.latitude, "the box has to contain the northern pin")
        assertTrue(move.west < brighton.longitude && move.east > brighton.longitude)
    }

    /**
     * A single pin has no box, so one is drawn around it: fitting a
     * zero-width box is a camera at maximum zoom on a pinhead.
     */
    @Test
    fun `a lone pin off screen is fitted with room around it`() {
        val move = TimelineCamera.decide(overManchester, listOf(brighton))

        assertTrue(move is CameraMove.Fit)
        assertEquals(brighton.latitude - TimelineCamera.SINGLE_PIN_PADDING, move.south, 1e-9)
        assertEquals(brighton.latitude + TimelineCamera.SINGLE_PIN_PADDING, move.north, 1e-9)
        assertTrue(move.east > move.west, "a lone pin must not produce a box of no width")
    }

    /**
     * Fitting Inverness and Brighton at once is a map of the sea with two dots
     * on it, which answers nobody's question about what is on next Tuesday.
     */
    @Test
    fun `pins scattered across the country go to the nearest one instead`() {
        val move = TimelineCamera.decide(overManchester, listOf(inverness, brighton))

        assertTrue(move is CameraMove.Centre, "a country-wide spread is not worth fitting")
        // Manchester is nearer Brighton than Inverness, by a little.
        assertEquals(brighton.latitude, move.latitude, 1e-9)
        assertEquals(brighton.longitude, move.longitude, 1e-9)
    }

    /**
     * "Nearest" is nearest to where the rider was looking, not to the middle
     * of the country: the same two pins give a different answer depending on
     * which end of the map the rider is at.
     */
    @Test
    fun `the nearest one is nearest to where the rider was looking`() {
        val overOrkney = MapViewport(south = 58.9, west = -3.2, north = 59.1, east = -2.8)

        val move = TimelineCamera.decide(overOrkney, listOf(inverness, brighton))

        assertTrue(move is CameraMove.Centre, "a country-wide spread is not worth fitting")
        assertEquals(inverness.latitude, move.latitude, 1e-9)
    }

    @Test
    fun `a viewport knows what is inside it`() {
        assertTrue(overManchester.contains(manchester))
        assertTrue(!overManchester.contains(leeds))
        assertEquals(53.48, overManchester.centre.latitude, 1e-9)
    }

    /**
     * A rider on the other side of the world, which the map reports by handing
     * back a west that is *east* of its east: the box straddles the
     * antimeridian and longitude has run off the end of the number line. A
     * plain `west..east` range is empty for that, so every pin read as off
     * screen and the camera chased each one in turn.
     */
    @Test
    fun `a viewport that wraps round the back of the world still knows what is inside it`() {
        val overFiji = MapViewport(south = -18.5, west = 177.0, north = -17.5, east = -178.0)

        assertTrue(overFiji.contains(MapPoint(-18.0, 179.5)), "just west of the dateline")
        assertTrue(overFiji.contains(MapPoint(-18.0, -179.0)), "just east of it")
        assertTrue(overFiji.contains(MapPoint(-18.0, 177.5)))
        assertTrue(!overFiji.contains(MapPoint(-18.0, 150.0)), "a long way west of the box")
        assertTrue(!overFiji.contains(MapPoint(-18.0, -100.0)), "a long way east of it")
        assertTrue(!overFiji.contains(MapPoint(-30.0, 179.5)), "the right longitude, the wrong latitude")

        // And its middle is on the dateline rather than at the far side of the
        // world, which is where averaging the two numbers would have put it.
        assertEquals(179.5, overFiji.centre.longitude, 1e-9)
    }
}
