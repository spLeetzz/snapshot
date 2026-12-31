package app.snapshot.ml

import android.content.Context
import android.os.Build
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Owns all LiteRT [Interpreter] and [GpuDelegate] resources for Pass 1.
 *
 * Models are loaded from `assets/` via a read-only memory map (`AssetFileDescriptor` +
 * `FileChannel.map`) so model weights are never copied onto the Java heap. When a model asset
 * cannot be mapped (for example when packaged compressed), loading falls back to a direct
 * [ByteBuffer]. GPU acceleration is attempted through [CompatibilityList] and [GpuDelegate] and
 * transparently falls back to XNNPACK CPU (`numThreads = 4`) when the device is unsupported or
 * delegate initialization fails for any reason.
 *
 * [close] is explicit and synchronized; it closes every open interpreter and GPU delegate so
 * Pass 1 stays inside the < 200 MB RSS budget before Pass 3 starts.
 */
class ModelStore(private val context: Context) : AutoCloseable {

    /**
     * Handle to one loaded model. Closing the handle releases its interpreter and delegate;
     * closing the owning [ModelStore] releases all remaining handles.
     */
    class ModelHandle internal constructor(
        val interpreter: Interpreter,
        val usingGpu: Boolean,
        internal val modelBuffer: ByteBuffer,
        private val delegate: GpuDelegate?,
        private val owner: ModelStore,
    ) : AutoCloseable {
        private var closed = false

        override fun close() {
            owner.release(this)
        }

        internal fun closeInternal() {
            if (closed) return
            closed = true
            try {
                interpreter.close()
            } catch (_: Exception) {
            }
            if (delegate != null) {
                try {
                    delegate.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private val handles = ArrayList<ModelHandle>()
    private var closed = false

    /**
     * Returns true when [assetName] exists in the APK's `assets/` directory so the UI can tell
     * the user when `.tflite` weights have not been placed in `app/src/main/assets/`.
     */
    @Synchronized
    fun isModelAvailable(assetName: String): Boolean {
        return try {
            context.assets.open(assetName).use { true }
        } catch (_: IOException) {
            false
        }
    }

    /**
     * Loads [assetName] and returns a tracked [ModelHandle], or null if the asset is missing or
     * cannot be loaded. The caller must close the returned handle (or close this store).
     */
    @Synchronized
    fun openInterpreter(assetName: String, preferGpu: Boolean = true): ModelHandle? {
        check(!closed) { "ModelStore is closed" }
        val modelBuffer = mapAsset(assetName) ?: return null

        if (preferGpu && !isGpuKnownUnsupported(assetName)) {
            val gpuHandle = tryOpenWithGpu(assetName, modelBuffer)
            if (gpuHandle != null) {
                handles.add(gpuHandle)
                return gpuHandle
            }
            markGpuUnsupported(assetName)
        }

        val cpuHandle = try {
            modelBuffer.rewind()
            val options = Interpreter.Options()
                .setNumThreads(optimalCpuThreads())
                .setUseXNNPACK(true)
            val interpreter = Interpreter(modelBuffer, options)
            ModelHandle(
                interpreter = interpreter,
                usingGpu = false,
                modelBuffer = modelBuffer,
                delegate = null,
                owner = this,
            )
        } catch (t: Throwable) {
            if (t is OutOfMemoryError) throw t
            Log.w(TAG, "Failed to create XNNPACK CPU interpreter for $assetName", t)
            null
        }
        if (cpuHandle != null) {
            handles.add(cpuHandle)
        }
        return cpuHandle
    }

    private fun tryOpenWithGpu(assetName: String, modelBuffer: ByteBuffer): ModelHandle? {
        var activeDelegate: GpuDelegate? = null
        try {
            CompatibilityList().use { compatibility ->
                if (!compatibility.isDelegateSupportedOnThisDevice) {
                    Log.i(TAG, "GPU delegate unsupported on this device; using XNNPACK CPU for $assetName")
                    return null
                }
                val delegate = GpuDelegate(compatibility.bestOptionsForThisDevice)
                activeDelegate = delegate
                try {
                    modelBuffer.rewind()
                    val options = Interpreter.Options().addDelegate(delegate)
                    val interpreter = Interpreter(modelBuffer, options)
                    return ModelHandle(
                        interpreter = interpreter,
                        usingGpu = true,
                        modelBuffer = modelBuffer,
                        delegate = delegate,
                        owner = this,
                    )
                } catch (t: Throwable) {
                    closeDelegateQuietly(delegate)
                    activeDelegate = null
                    if (t is OutOfMemoryError) throw t
                    Log.w(TAG, "GPU interpreter init failed for $assetName; falling back to XNNPACK CPU", t)
                }
            }
        } catch (t: Throwable) {
            activeDelegate?.let(::closeDelegateQuietly)
            if (t is OutOfMemoryError) throw t
            Log.w(TAG, "GPU delegate unavailable for $assetName; falling back to XNNPACK CPU", t)
        }
        return null
    }

    private fun isGpuKnownUnsupported(assetName: String): Boolean {
        return try {
            val prefs = context.getSharedPreferences(GPU_PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getString(gpuFailureKey(assetName), null) == Build.FINGERPRINT
        } catch (_: Throwable) {
            false
        }
    }

    private fun markGpuUnsupported(assetName: String) {
        try {
            val prefs = context.getSharedPreferences(GPU_PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(gpuFailureKey(assetName), Build.FINGERPRINT).apply()
        } catch (_: Throwable) {
        }
    }

    private fun gpuFailureKey(assetName: String): String =
        "gpu_fail_v${GPU_CACHE_VERSION}_$assetName"

    private fun optimalCpuThreads(): Int {
        val cores = Runtime.getRuntime().availableProcessors()
        return cores.coerceIn(2, MAX_CPU_THREADS)
    }

    private fun closeDelegateQuietly(delegate: GpuDelegate) {
        try {
            delegate.close()
        } catch (_: Exception) {
        }
    }

    private fun mapAsset(assetName: String): ByteBuffer? {
        try {
            context.assets.openFd(assetName).use { afd ->
                val length = afd.length
                if (length > 0L) {
                    afd.createInputStream().use { input ->
                        val mapped = input.channel.map(
                            FileChannel.MapMode.READ_ONLY,
                            afd.startOffset,
                            length,
                        )
                        mapped.order(ByteOrder.nativeOrder())
                        return mapped
                    }
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "Memory-mapped load unavailable for $assetName; falling back to stream", e)
        }
        return try {
            val bytes = context.assets.open(assetName).use { it.readBytes() }
            if (bytes.isEmpty()) {
                null
            } else {
                val direct = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
                direct.put(bytes)
                direct.rewind()
                direct
            }
        } catch (e: IOException) {
            Log.w(TAG, "Model asset not found: $assetName", e)
            null
        }
    }

    @Synchronized
    internal fun release(handle: ModelHandle) {
        handles.remove(handle)
        handle.closeInternal()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        while (handles.isNotEmpty()) {
            handles.removeAt(handles.lastIndex).closeInternal()
        }
    }

    companion object {
        /** Default YOLOv9-T (MIT, 320x320) detector asset in `app/src/main/assets/`. */
        const val ASSET_YOLO_DETECTOR: String = "yolov9t_320.tflite"

        /** Default Intel OmniScaleNet Re-ID 0287 (Apache-2.0) embedder asset in `app/src/main/assets/`. */
        const val ASSET_OSNET_EMBEDDER: String = "reid_osnet_0287.tflite"

        private const val MAX_CPU_THREADS = 4
        private const val GPU_PREFS_NAME = "snapshot_model_store_prefs"
        private const val GPU_CACHE_VERSION = 2
        private const val TAG = "ModelStore"
    }
}
