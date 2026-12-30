package app.snapshot.worker

import android.content.Context
import android.os.Build
import android.os.PowerManager

/**
 * Pacing applied to the serial pipeline when the device heats up.
 * [strideMultiplier] widens analysis/render batch intervals; [interBatchSleepMs] is the
 * pause inserted between progress batches so the VPU/GPU can cool down.
 */
data class ThermalPacing(
    val strideMultiplier: Float,
    val interBatchSleepMs: Long,
)

object ThermalPacer {
    private const val HEADROOM_WINDOW_SEC = 10
    private const val MODERATE_HEADROOM = 0.80f
    private const val SEVERE_HEADROOM = 0.95f

    private val NORMAL = ThermalPacing(strideMultiplier = 1.0f, interBatchSleepMs = 0L)
    private val MODERATE = ThermalPacing(strideMultiplier = 1.5f, interBatchSleepMs = 5L)
    private val SEVERE = ThermalPacing(strideMultiplier = 2.0f, interBatchSleepMs = 20L)

    /**
     * Pure-Kotlin pacing decision so it is unit-testable on a plain JVM.
     *
     * [thermalStatus] is a [PowerManager.THERMAL_STATUS_*] value; [headroom] is the
     * `getThermalHeadroom(10)` forecast (0.0 = cool, 1.0 = throttling imminent), or null when
     * unavailable.
     */
    fun computePacing(thermalStatus: Int, headroom: Float?): ThermalPacing {
        val h = headroom?.takeIf { !it.isNaN() }
        return when {
            thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE ||
                (h != null && h >= SEVERE_HEADROOM) -> SEVERE

            thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE ||
                (h != null && h >= MODERATE_HEADROOM) -> MODERATE

            else -> NORMAL
        }
    }

    fun currentPacing(context: Context): ThermalPacing {
        val powerManager = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return NORMAL
        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            powerManager.currentThermalStatus
        } else {
            PowerManager.THERMAL_STATUS_NONE
        }
        val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { powerManager.getThermalHeadroom(HEADROOM_WINDOW_SEC) }
                .getOrNull()
                ?.takeIf { !it.isNaN() && !it.isInfinite() }
        } else {
            null
        }
        return computePacing(thermalStatus, headroom)
    }
}
