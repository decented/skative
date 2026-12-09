package dev.forgesworn.skative.media

import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** A preview frame: ARGB pixels, row by row from the top-left. */
class PreviewFrame(val width: Int, val height: Int, val pixels: IntArray) {
    init {
        require(pixels.size == width * height) { "$width x $height needs ${width * height} pixels" }
    }
}

/**
 * The Finish step's still (§37a.3): one frame of the first clip through the look, on the CPU.
 * The same maths as `assets/shaders/skative_*_es2.glsl`, nearest-neighbour, for a small frame;
 * the export itself runs the shaders. Pure, so it is tested.
 */
object LookPreview {

    /**
     * [frame] through [look]. ANALOG crops to 4:3 only when the clip [fills] the part's frame
     * ([PartPlan.fillsFrame]); a clip the other way round is fitted whole in the export, so the
     * still keeps all of it too.
     */
    fun apply(look: PartLook, frame: PreviewFrame, fills: Boolean = true): PreviewFrame = when (look) {
        PartLook.NONE -> frame
        PartLook.FISHEYE -> fisheye(frame)
        PartLook.ANALOG -> analog(if (fills) crop43(frame) else frame)
    }

    /** The middle 4:3 (or 3:4) of [frame], as ANALOG's Presentation crops a clip the frame's way round. */
    fun crop43(frame: PreviewFrame): PreviewFrame {
        val landscape = frame.width >= frame.height
        val (w, h) = if (landscape) {
            minOf(frame.width, (frame.height * 4.0 / 3.0).roundToInt()) to minOf(frame.height, (frame.width * 3.0 / 4.0).roundToInt())
        } else {
            minOf(frame.width, (frame.height * 3.0 / 4.0).roundToInt()) to minOf(frame.height, (frame.width * 4.0 / 3.0).roundToInt())
        }
        val left = (frame.width - w) / 2
        val top = (frame.height - h) / 2
        val out = IntArray(w * h) { i -> frame.pixels[(top + i / w) * frame.width + left + i % w] }
        return PreviewFrame(w, h, out)
    }

    fun fisheye(
        frame: PreviewFrame,
        k1: Float = LookShaders.FISHEYE_K1,
        k2: Float = LookShaders.FISHEYE_K2,
        vignette: Float = LookShaders.FISHEYE_VIGNETTE,
    ): PreviewFrame {
        val w = frame.width
        val h = frame.height
        val aspect = w.toDouble() / h
        val halfDiagonal = 0.5 * sqrt(aspect * aspect + 1.0)
        val corner = 1.0 + k1 + k2
        val out = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val cx = (x + 0.5) / w - 0.5
                val cy = (y + 0.5) / h - 0.5
                val r = sqrt(cx * aspect * cx * aspect + cy * cy) / halfDiagonal
                val r2 = r * r
                val scale = (1.0 + k1 * r2 + k2 * r2 * r2) / corner
                val source = sample(frame, 0.5 + cx * scale, 0.5 + cy * scale)
                val dark = 1.0 - vignette * smoothstep(0.45, 1.05, r)
                out[y * w + x] = scaled(source, dark)
            }
        }
        return PreviewFrame(w, h, out)
    }

    /** Softening, chroma bleed, grain and scanlines, as the ANALOG shader; [seed] stands in for its time. */
    fun analog(frame: PreviewFrame, seed: Float = 0f): PreviewFrame {
        val w = frame.width
        val h = frame.height
        val lines = h / LookShaders.ANALOG_ROWS_PER_LINE
        val out = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                fun at(dx: Double, dy: Double) = rgb(frame.pixels[clampIndex(x + dx, y + dy, w, h)])
                val soft = DoubleArray(3) { c ->
                    at(0.0, 0.0)[c] * 0.4 + (at(1.5, 0.0)[c] + at(-1.5, 0.0)[c]) * 0.2 + (at(0.0, 1.0)[c] + at(0.0, -1.0)[c]) * 0.1
                }
                val yuv = toYuv(soft)
                val near = toYuv(at(-4.0, 0.0))
                val far = toYuv(at(-8.0, 0.0))
                yuv[1] = (yuv[1] * 0.4 + near[1] * 0.35 + far[1] * 0.25) * 0.85
                yuv[2] = (yuv[2] * 0.4 + near[2] * 0.35 + far[2] * 0.25) * 0.85
                yuv[0] += (hash(x + seed * 61.0, y + seed * 17.0) - 0.5) * 0.06
                val v = (y + 0.5) / h
                val line = 0.5 + 0.5 * cos(v * lines * 6.2831853)
                yuv[0] *= 1.0 - 0.07 * line
                val back = toRgb(yuv)
                out[y * w + x] = argb(DoubleArray(3) { back[it].coerceIn(0.0, 1.0) * 0.94 + 0.03 })
            }
        }
        return PreviewFrame(w, h, out)
    }

    private fun sample(frame: PreviewFrame, u: Double, v: Double): Int {
        val x = (u * frame.width).toInt().coerceIn(0, frame.width - 1)
        val y = (v * frame.height).toInt().coerceIn(0, frame.height - 1)
        return frame.pixels[y * frame.width + x]
    }

    private fun clampIndex(x: Double, y: Double, w: Int, h: Int): Int =
        y.roundToInt().coerceIn(0, h - 1) * w + x.roundToInt().coerceIn(0, w - 1)

    private fun smoothstep(edge0: Double, edge1: Double, x: Double): Double {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0.0, 1.0)
        return t * t * (3 - 2 * t)
    }

    private fun hash(x: Double, y: Double): Double {
        val s = sin(x * 12.9898 + y * 78.233) * 43758.5453
        return s - floor(s)
    }

    private fun rgb(pixel: Int) = doubleArrayOf(
        (pixel shr 16 and 0xFF) / 255.0,
        (pixel shr 8 and 0xFF) / 255.0,
        (pixel and 0xFF) / 255.0,
    )

    private fun argb(c: DoubleArray): Int =
        (0xFF shl 24) or
            ((c[0] * 255).roundToInt().coerceIn(0, 255) shl 16) or
            ((c[1] * 255).roundToInt().coerceIn(0, 255) shl 8) or
            (c[2] * 255).roundToInt().coerceIn(0, 255)

    private fun scaled(pixel: Int, by: Double): Int = argb(rgb(pixel).map { it * by }.toDoubleArray())

    private fun toYuv(c: DoubleArray): DoubleArray {
        val y = c[0] * 0.299 + c[1] * 0.587 + c[2] * 0.114
        return doubleArrayOf(y, (c[2] - y) * 0.565, (c[0] - y) * 0.713)
    }

    private fun toRgb(yuv: DoubleArray) = doubleArrayOf(
        yuv[0] + 1.403 * yuv[2],
        yuv[0] - 0.344 * yuv[1] - 0.714 * yuv[2],
        yuv[0] + 1.770 * yuv[1],
    )
}
