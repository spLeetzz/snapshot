package app.snapshot.model

import kotlin.math.max
import kotlin.math.min

/**
 * Axis-aligned bounding box in upright source pixel coordinates [x1, y1, x2, y2],
 * where (0, 0) is top-left of the rotation-normalized upright frame.
 */
data class BoxPx(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
) {
    val width: Float get() = max(0f, x2 - x1)
    val height: Float get() = max(0f, y2 - y1)
    val area: Float get() = width * height
    val cx: Float get() = (x1 + x2) * 0.5f
    val cy: Float get() = (y1 + y2) * 0.5f
    val aspectRatio: Float get() = if (height > 1e-5f) width / height else 0f

    fun clampTo(srcW: Int, srcH: Int): BoxPx {
        val w = srcW.toFloat()
        val h = srcH.toFloat()
        val nx1 = x1.coerceIn(0f, w)
        val ny1 = y1.coerceIn(0f, h)
        val nx2 = x2.coerceIn(nx1, w)
        val ny2 = y2.coerceIn(ny1, h)
        return BoxPx(nx1, ny1, nx2, ny2)
    }

    fun isEdgeClipped(srcW: Int, srcH: Int, edgeTolPx: Float = 4f): Boolean {
        return x1 <= edgeTolPx || y1 <= edgeTolPx ||
            x2 >= (srcW - edgeTolPx) || y2 >= (srcH - edgeTolPx)
    }

    companion object {
        fun iou(a: BoxPx, b: BoxPx): Float {
            val ix1 = max(a.x1, b.x1)
            val iy1 = max(a.y1, b.y1)
            val ix2 = min(a.x2, b.x2)
            val iy2 = min(a.y2, b.y2)
            val inter = max(0f, ix2 - ix1) * max(0f, iy2 - iy1)
            if (inter <= 0f) return 0f
            val union = a.area + b.area - inter
            return inter / max(union, 1e-6f)
        }

        /**
         * Fraction of the smaller box covered by the larger box.
         * Catches partial-body / head-only duplicate boxes inside a full-body box.
         */
        fun containment(a: BoxPx, b: BoxPx): Float {
            val ix1 = max(a.x1, b.x1)
            val iy1 = max(a.y1, b.y1)
            val ix2 = min(a.x2, b.x2)
            val iy2 = min(a.y2, b.y2)
            val inter = max(0f, ix2 - ix1) * max(0f, iy2 - iy1)
            if (inter <= 0f) return 0f
            val minArea = min(a.area, b.area)
            return inter / max(minArea, 1e-6f)
        }
    }
}

/**
 * Center-sized crop window in upright source pixel coordinates.
 */
data class CropRectPx(
    val cx: Float,
    val cy: Float,
    val cw: Float,
    val ch: Float,
) {
    val x1: Float get() = cx - cw * 0.5f
    val y1: Float get() = cy - ch * 0.5f
    val x2: Float get() = cx + cw * 0.5f
    val y2: Float get() = cy + ch * 0.5f
    val aspectRatio: Float get() = if (ch > 1e-5f) cw / ch else 0f

    fun lerpTo(other: CropRectPx, t: Float): CropRectPx {
        val alpha = t.coerceIn(0f, 1f)
        return CropRectPx(
            cx = cx + (other.cx - cx) * alpha,
            cy = cy + (other.cy - cy) * alpha,
            cw = cw + (other.cw - cw) * alpha,
            ch = ch + (other.ch - ch) * alpha,
        )
    }
}
