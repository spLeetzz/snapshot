package app.snapshot.media.gl

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import app.snapshot.model.EdlPlan

/**
 * Media3 [GlEffect] shared by ExoPlayer live preview (`useSourcePts = true`) and
 * Media3 Transformer Pass 3 export (`useSourcePts = false`).
 */
@UnstableApi
class SnapshotGlEffect(
    val edlProvider: () -> EdlPlan,
    val useSourcePts: Boolean = false,
) : GlEffect {
    constructor(edlPlan: EdlPlan, useSourcePts: Boolean = false) : this({ edlPlan }, useSourcePts)

    val edlPlan: EdlPlan get() = edlProvider()

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        SnapshotGlShaderProgram(context, useHdr, edlProvider, useSourcePts)
}
