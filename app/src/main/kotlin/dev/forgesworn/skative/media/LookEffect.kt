package dev.forgesworn.skative.media

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.io.IOException

/** The look's shaders, in `assets/shaders/` the way Media3's own effects keep theirs. */
internal object LookShaders {
    const val VERTEX = "shaders/skative_look_vertex_es2.glsl"
    const val FISHEYE = "shaders/skative_fisheye_es2.glsl"
    const val ANALOG = "shaders/skative_analog_es2.glsl"

    /** What the effect binds by name, so a test can check the sources declare every one. */
    const val POSITION = "aFramePosition"
    const val SAMPLER = "uTexSampler"
    val fisheyeUniforms = listOf(SAMPLER, "uAspect", "uK1", "uK2", "uVignette")
    val analogUniforms = listOf(SAMPLER, "uTexelSize", "uTime", "uLines")

    fun fragmentFor(look: PartLook): String? = when (look) {
        PartLook.NONE -> null
        PartLook.FISHEYE -> FISHEYE
        PartLook.ANALOG -> ANALOG
    }

    /** The VX1000-ish barrel (§37a.3). */
    const val FISHEYE_K1 = 0.35f
    const val FISHEYE_K2 = 0.1f
    const val FISHEYE_VIGNETTE = 0.55f

    /** Grain time wraps, so it stays precise however long the part is. */
    const val ANALOG_TIME_WRAP_S = 8f

    /** A scanline every two output rows. */
    const val ANALOG_ROWS_PER_LINE = 2f
}

/** A look's shader would not load or compile on this phone. The export falls back to no look. */
class LookShaderException(val look: PartLook, cause: Throwable) : Exception("the $look look's shader failed", cause)

/** Thrown by [PartExporter.export] when the plan's look cannot be made here; nothing was written. */
class LookUnavailableException(val look: PartLook, cause: Throwable? = null) : Exception("the $look look is unavailable", cause)

/** Whether [failure] was caused by a look's shader, anywhere down its causes. */
internal fun Throwable.lookShaderCause(): LookShaderException? =
    generateSequence(this) { it.cause }.take(16).filterIsInstance<LookShaderException>().firstOrNull()

/**
 * FISHEYE or ANALOG as a Media3 [GlEffect] (§37a.3): one full-frame pass of the look's fragment
 * shader. [clock] keeps ANALOG's grain moving with the item's own time.
 */
@OptIn(UnstableApi::class)
internal class LookEffect(private val look: PartLook, private val clock: ItemClock) : GlEffect {
    init {
        require(look != PartLook.NONE) { "no look is no effect" }
    }

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        LookShaderProgram(context, useHdr, look, clock)
}

@OptIn(UnstableApi::class)
private class LookShaderProgram(
    context: Context,
    useHdr: Boolean,
    private val look: PartLook,
    private val clock: ItemClock,
) : BaseGlShaderProgram(/* useHighPrecisionColorComponents= */ useHdr, /* texturePoolCapacity= */ 1) {

    private val program: GlProgram = try {
        GlProgram(context, LookShaders.VERTEX, checkNotNull(LookShaders.fragmentFor(look)))
    } catch (failure: IOException) {
        throw VideoFrameProcessingException(LookShaderException(look, failure))
    } catch (failure: GlUtil.GlException) {
        throw VideoFrameProcessingException(LookShaderException(look, failure))
    }

    private var width = 1
    private var height = 1

    init {
        program.setBufferAttribute(
            LookShaders.POSITION,
            GlUtil.getNormalizedCoordinateBounds(),
            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
        )
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        width = inputWidth.coerceAtLeast(1)
        height = inputHeight.coerceAtLeast(1)
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform(LookShaders.SAMPLER, inputTexId, /* texUnitIndex= */ 0)
            when (look) {
                PartLook.FISHEYE -> {
                    program.setFloatUniform("uAspect", width.toFloat() / height)
                    program.setFloatUniform("uK1", LookShaders.FISHEYE_K1)
                    program.setFloatUniform("uK2", LookShaders.FISHEYE_K2)
                    program.setFloatUniform("uVignette", LookShaders.FISHEYE_VIGNETTE)
                }
                PartLook.ANALOG -> {
                    val seconds = (clock.localMs(presentationTimeUs) / 1_000.0).toFloat()
                    program.setFloatsUniform("uTexelSize", floatArrayOf(1f / width, 1f / height))
                    program.setFloatUniform("uTime", seconds.mod(LookShaders.ANALOG_TIME_WRAP_S))
                    program.setFloatUniform("uLines", height / LookShaders.ANALOG_ROWS_PER_LINE)
                }
                PartLook.NONE -> Unit
            }
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } catch (failure: GlUtil.GlException) {
            throw VideoFrameProcessingException(failure, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try {
            program.delete()
        } catch (failure: GlUtil.GlException) {
            throw VideoFrameProcessingException(failure)
        }
    }
}
