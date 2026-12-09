package dev.forgesworn.skative.media

import androidx.media3.common.C
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The part's Media3 effects, where they are maths rather than GL (§37a.2, §37a.3). */
class PartEffectsTest {

    // --- the item's clock ----------------------------------------------------------

    @Test
    fun `a first frame on the part's timeline is measured from the item's start`() {
        assertEquals(4_500_000L, ItemClock.baseFor(firstUs = 4_500_000L, itemStartUs = 4_500_000L))
        // A clipped item's first frame can land a little after its cut.
        assertEquals(4_500_000L, ItemClock.baseFor(firstUs = 4_533_000L, itemStartUs = 4_500_000L))
    }

    @Test
    fun `a first frame in the item's own time is measured from zero`() {
        assertEquals(0L, ItemClock.baseFor(firstUs = 20_000L, itemStartUs = 4_500_000L))
    }

    @Test
    fun `a first frame on neither is its own base`() {
        assertEquals(9_000_000L, ItemClock.baseFor(firstUs = 9_000_000L, itemStartUs = 4_500_000L))
    }

    // --- sound through a transition --------------------------------------------------

    @Test
    fun `the gain ramps with the transition and holds the base gain between`() {
        val gain = FadeGain(gain = 1f, durationMs = 2_000L, inMs = 200L, outMs = 300L)
        val rate = 48_000
        assertEquals(0f, gain.getGainFactorAtSamplePosition(0L, rate))
        assertEquals(0.5f, gain.getGainFactorAtSamplePosition(4_800L, rate), 1e-4f)
        assertEquals(1f, gain.getGainFactorAtSamplePosition(48_000L, rate))
        assertEquals(0.5f, gain.getGainFactorAtSamplePosition(48L * 1_850L, rate), 1e-4f)

        val quiet = FadeGain(gain = 0.25f, durationMs = 2_000L, inMs = 0L, outMs = 0L)
        assertEquals(0.25f, quiet.getGainFactorAtSamplePosition(48_000L, rate))
    }

    @Test
    fun `unity is reported only where the gain really is one`() {
        val rate = 48_000
        val fades = FadeGain(gain = 1f, durationMs = 2_000L, inMs = 200L, outMs = 300L)
        assertEquals(C.TIME_UNSET, fades.isUnityUntil(0L, rate))
        // From the end of the fade-in to the start of the fade-out, at 1700 ms.
        assertEquals(48L * 1_700L + 1, fades.isUnityUntil(48L * 500L, rate))
        assertEquals(C.TIME_UNSET, fades.isUnityUntil(48L * 1_800L, rate))

        val noOut = FadeGain(gain = 1f, durationMs = 2_000L, inMs = 200L, outMs = 0L)
        assertEquals(C.TIME_END_OF_SOURCE, noOut.isUnityUntil(48L * 500L, rate))

        val quiet = FadeGain(gain = 0.25f, durationMs = 2_000L, inMs = 0L, outMs = 0L)
        assertEquals(C.TIME_UNSET, quiet.isUnityUntil(48L * 500L, rate))
    }

    @Test
    fun `wherever the gain is exactly one, unity is reported with an end past the position`() {
        // GainProcessor checks this per buffer: "Expected a valid end boundary for unity region".
        listOf(44_100, 48_000).forEach { rate ->
            listOf(
                FadeGain(1f, 2_000L, 200L, 300L),
                FadeGain(1f, 500L, 250L, 250L),
                FadeGain(1f, 4_233L, 0L, 200L),
                FadeGain(0.25f, 2_000L, 200L, 200L),
            ).forEach { gain ->
                for (position in 0L..(rate * 5L) step 7L) {
                    val unity = gain.getGainFactorAtSamplePosition(position, rate) == 1f
                    val until = gain.isUnityUntil(position, rate)
                    if (unity) {
                        assertTrue(until == C.TIME_END_OF_SOURCE || until > position, "$position at $rate: $until")
                    } else {
                        assertEquals(C.TIME_UNSET, until, "$position at $rate")
                    }
                    if (until != C.TIME_UNSET && until != C.TIME_END_OF_SOURCE) {
                        // The whole run it claims really is unity.
                        assertEquals(1f, gain.getGainFactorAtSamplePosition(until - 1, rate), "$position..$until at $rate")
                    }
                }
            }
        }
    }

    // --- placement ---------------------------------------------------------------------

    @Test
    fun `text sits top, middle or bottom, centred across, and the date stamp bottom right`() {
        val top = OverlayAnchors.forText(TextPosition.TOP)
        val bottom = OverlayAnchors.forText(TextPosition.BOTTOM)
        val middle = OverlayAnchors.forText(TextPosition.MIDDLE)
        assertTrue(top.frameY > 0f && top.overlayY == 1f)
        assertTrue(bottom.frameY < 0f && bottom.overlayY == -1f)
        assertEquals(OverlayAnchor(0f, 0f, 0f, 0f), middle)
        listOf(top, middle, bottom).forEach { assertEquals(0f, it.frameX) }
        val stamp = OverlayAnchors.dateStamp
        assertTrue(stamp.frameX > 0.5f && stamp.frameY < -0.5f)
        assertEquals(1f to -1f, stamp.overlayX to stamp.overlayY)
        // With the stamp in the part, bottom text clears it: the stamp (4.5% of the short side,
        // padded) stays under an eighth of the frame's height, and the text's bottom edge sits
        // at least that far above the stamp's.
        val clear = OverlayAnchors.forText(TextPosition.BOTTOM, clearOfStamp = true)
        assertTrue(clear.frameY - stamp.frameY >= 0.2f)
        assertEquals(top, OverlayAnchors.forText(TextPosition.TOP, clearOfStamp = true))
        // Inside the frame, so nothing is pushed off its edge.
        listOf(top, middle, bottom, stamp).forEach {
            assertTrue(it.frameX in -1f..1f && it.frameY in -1f..1f)
        }
    }

    // --- the looks' shaders ---------------------------------------------------------------

    private fun asset(path: String): String {
        val file = listOf(File("src/main/assets/$path"), File("app/src/main/assets/$path")).first { it.exists() }
        return file.readText()
    }

    /** Without a GLSL ES validator offline (glslc only takes SPIR-V targets), check what the effect binds is declared. */
    @Test
    fun `every name the look binds is declared in its shader`() {
        val vertex = asset(LookShaders.VERTEX)
        assertTrue(vertex.startsWith("#version 100"))
        assertTrue(Regex("attribute\\s+vec4\\s+${LookShaders.POSITION};").containsMatchIn(vertex))
        assertTrue("varying vec2 vTexSamplingCoord;" in vertex)

        mapOf(
            LookShaders.FISHEYE to LookShaders.fisheyeUniforms,
            LookShaders.ANALOG to LookShaders.analogUniforms,
        ).forEach { (path, uniforms) ->
            val source = asset(path)
            assertTrue(source.startsWith("#version 100"), path)
            assertTrue("precision mediump float;" in source, path)
            assertTrue("varying vec2 vTexSamplingCoord;" in source, path)
            assertTrue("gl_FragColor" in source, path)
            assertEquals(source.count { it == '{' }, source.count { it == '}' }, path)
            assertEquals(source.count { it == '(' }, source.count { it == ')' }, path)
            uniforms.forEach { name ->
                val declared = Regex("uniform\\s+\\w+\\s+$name;")
                assertTrue(declared.containsMatchIn(source), "$path declares $name")
                // Declared and used: an unused uniform is compiled out, and binding it would fail.
                assertTrue(source.split(name).size > 2, "$path uses $name")
            }
        }
    }

    @Test
    fun `each look has its shader and no look has none`() {
        assertNull(LookShaders.fragmentFor(PartLook.NONE))
        assertNotNull(LookShaders.fragmentFor(PartLook.FISHEYE))
        assertNotNull(LookShaders.fragmentFor(PartLook.ANALOG))
    }

    @Test
    fun `a shader failure is found however deep the export wrapped it`() {
        val shader = LookShaderException(PartLook.ANALOG, IllegalStateException("compile"))
        val wrapped = RuntimeException("export", RuntimeException("frame processing", shader))
        assertEquals(shader, wrapped.lookShaderCause())
        assertNull(RuntimeException("other").lookShaderCause())
    }
}
