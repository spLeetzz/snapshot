package app.snapshot.media.gl

import app.snapshot.model.FallbackBackground
import app.snapshot.model.FrameRenderMode
import app.snapshot.model.MutableKeyframeSample

/**
 * Reusable zero-allocation uniform block consumed by [SnapshotGlShaderProgram].
 *
 * Coordinate conventions (OpenGL ES framebuffer origin is bottom-left):
 * - Output coordinates (`dst*`, `r*`) are normalized output-frame coordinates:
 *   x in [0, 1] left -> right, y in [0, 1] bottom -> top.
 *   The fragment shader's `vTexCoord = aPosition * 0.5 + 0.5` uses this exact space.
 * - Source coordinates (`src*`) are normalized input-texture UVs:
 *   u in [0, 1] left -> right, v in [0, 1] bottom -> top of the upright source image.
 *   Model/source pixel boxes are top-left origin, so pixel y maps to `v = 1 - y / srcH`.
 */
class MutableShaderUniforms {
    var modeInt: Int = ShaderUniformMath.MODE_FULL_FRAME
    var dstX0: Float = 0f
    var dstY0: Float = 0f
    var dstX1: Float = 1f
    var dstY1: Float = 1f
    var srcU0: Float = 0f
    var srcV0: Float = 0f
    var srcU1: Float = 1f
    var srcV1: Float = 1f
    var featherNorm: Float = 0f
    var rX0: Float = 0f
    var rY0: Float = 0f
    var rX1: Float = 0f
    var rY1: Float = 0f
    var useBlurBg: Boolean = false
}

object ShaderUniformMath {
    const val MODE_LOCKED_CROP: Int = 0
    const val MODE_FULL_FRAME: Int = 1
    const val MODE_FALLBACK_HOLD: Int = 2
    const val MODE_REDACT_TARGET: Int = 3

    /** Dim factor applied to the Dual-Kawase blur for the faint blur background. */
    const val FAINT_BLUR_DIM: Float = 0.22f

    /** Horizontal edge feather width in output pixels. */
    const val FEATHER_WIDTH_PX: Float = 10f

    private const val MIN_PILLARBOX_FEATHER_NORM: Float = 0.008f
    private const val MIN_PILLARBOX_MARGIN_PX: Float = 16f
    private const val ASPECT_EPSILON: Float = 1e-4f

    fun computeInto(
        sample: MutableKeyframeSample,
        srcW: Int,
        srcH: Int,
        outW: Int,
        outH: Int,
        fallbackBg: FallbackBackground,
        out: MutableShaderUniforms,
    ) {
        require(srcW > 0 && srcH > 0) { "Source dimensions must be positive: ${srcW}x$srcH" }
        require(outW > 0 && outH > 0) { "Output dimensions must be positive: ${outW}x$outH" }

        val srcWf = srcW.toFloat()
        val srcHf = srcH.toFloat()
        val outWf = outW.toFloat()
        val outHf = outH.toFloat()
        val outAspect = outWf / outHf

        val mode = when (sample.mode) {
            FrameRenderMode.LOCKED_CROP -> MODE_LOCKED_CROP
            FrameRenderMode.FULL_FRAME -> MODE_FULL_FRAME
            FrameRenderMode.FALLBACK_HOLD -> MODE_FALLBACK_HOLD
            FrameRenderMode.REDACT_TARGET -> MODE_REDACT_TARGET
        }
        out.modeInt = mode
        out.rX0 = 0f
        out.rY0 = 0f
        out.rX1 = 0f
        out.rY1 = 0f

        var hasBars = false

        when (sample.mode) {
            FrameRenderMode.LOCKED_CROP -> {
                val cx = sample.cropCx
                val cy = sample.cropCy
                val halfW = sample.cropCw * 0.5f
                val halfH = sample.cropCh * 0.5f
                var x1 = (cx - halfW).coerceIn(0f, srcWf)
                var y1 = (cy - halfH).coerceIn(0f, srcHf)
                var x2 = (cx + halfW).coerceIn(0f, srcWf)
                var y2 = (cy + halfH).coerceIn(0f, srcHf)
                if (!(x2 > x1) || !(y2 > y1)) {
                    x1 = 0f
                    y1 = 0f
                    x2 = srcWf
                    y2 = srcHf
                }
                out.srcU0 = x1 / srcWf
                out.srcU1 = x2 / srcWf
                out.srcV0 = 1f - y2 / srcHf
                out.srcV1 = 1f - y1 / srcHf
                fitRect((x2 - x1) / (y2 - y1), outAspect, out)
                hasBars = out.dstX0 > ASPECT_EPSILON || out.dstY0 > ASPECT_EPSILON
            }

            FrameRenderMode.FULL_FRAME -> {
                out.srcU0 = 0f
                out.srcV0 = 0f
                out.srcU1 = 1f
                out.srcV1 = 1f
                fitRect(srcWf / srcHf, outAspect, out)
                hasBars = out.dstX0 > ASPECT_EPSILON || out.dstY0 > ASPECT_EPSILON
            }

            FrameRenderMode.FALLBACK_HOLD -> {
                out.srcU0 = 0f
                out.srcV0 = 0f
                out.srcU1 = 1f
                out.srcV1 = 1f
                out.dstX0 = 0f
                out.dstY0 = 0f
                out.dstX1 = 1f
                out.dstY1 = 1f
                hasBars = false
            }

            FrameRenderMode.REDACT_TARGET -> {
                out.srcU0 = 0f
                out.srcV0 = 0f
                out.srcU1 = 1f
                out.srcV1 = 1f
                fitRect(srcWf / srcHf, outAspect, out)
                hasBars = out.dstX0 > ASPECT_EPSILON || out.dstY0 > ASPECT_EPSILON
                if (sample.hasTargetBox) {
                    val bx1 = sample.targetX1.coerceIn(0f, srcWf)
                    val by1 = sample.targetY1.coerceIn(0f, srcHf)
                    val bx2 = sample.targetX2.coerceIn(0f, srcWf)
                    val by2 = sample.targetY2.coerceIn(0f, srcHf)
                    if (bx2 > bx1 && by2 > by1) {
                        val dstW = out.dstX1 - out.dstX0
                        val dstH = out.dstY1 - out.dstY0
                        out.rX0 = (out.dstX0 + (bx1 / srcWf) * dstW).coerceIn(0f, 1f)
                        out.rX1 = (out.dstX0 + (bx2 / srcWf) * dstW).coerceIn(0f, 1f)
                        out.rY0 = (out.dstY1 - (by2 / srcHf) * dstH).coerceIn(0f, 1f)
                        out.rY1 = (out.dstY1 - (by1 / srcHf) * dstH).coerceIn(0f, 1f)
                    }
                }
            }
        }

        out.useBlurBg = fallbackBg == FallbackBackground.FAINT_BLUR &&
            (hasBars || mode == MODE_FALLBACK_HOLD || mode == MODE_REDACT_TARGET)

        val fgWidthPx = (out.dstX1 - out.dstX0) * outWf
        out.featherNorm = if (
            fallbackBg == FallbackBackground.FAINT_BLUR &&
            out.dstX0 > MIN_PILLARBOX_FEATHER_NORM &&
            fgWidthPx < outWf - MIN_PILLARBOX_MARGIN_PX
        ) {
            FEATHER_WIDTH_PX / outWf
        } else {
            0f
        }
    }

    private fun fitRect(contentAspect: Float, outAspect: Float, out: MutableShaderUniforms) {
        if (contentAspect < outAspect) {
            val widthNorm = contentAspect / outAspect
            val x0 = (1f - widthNorm) * 0.5f
            out.dstX0 = x0
            out.dstX1 = 1f - x0
            out.dstY0 = 0f
            out.dstY1 = 1f
        } else if (contentAspect > outAspect) {
            val heightNorm = outAspect / contentAspect
            val y0 = (1f - heightNorm) * 0.5f
            out.dstX0 = 0f
            out.dstX1 = 1f
            out.dstY0 = y0
            out.dstY1 = 1f - y0
        } else {
            out.dstX0 = 0f
            out.dstY0 = 0f
            out.dstX1 = 1f
            out.dstY1 = 1f
        }
    }
}
