package app.snapshot.media.io

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Publishes a finalized MP4 into MediaStore atomically using IS_PENDING = 1 -> 0.
 * On any failure the pending MediaStore row is deleted and the exception is rethrown.
 */
object AtomicMediaStorePublisher {
    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val ALBUM_DIRECTORY = "Snapshot"

    fun publishMp4(
        context: Context,
        tempOutputFile: File,
        displayName: String,
    ): Uri {
        if (!tempOutputFile.isFile) {
            throw IOException("Temp output file does not exist: $tempOutputFile")
        }
        val resolver = context.contentResolver
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val fileName = normalizeDisplayName(displayName)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_MOVIES}/$ALBUM_DIRECTORY",
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("Failed to insert MediaStore row for $fileName")
        try {
            FileInputStream(tempOutputFile).use { input ->
                val output = resolver.openOutputStream(uri)
                    ?: throw IOException("Failed to open MediaStore output stream for $uri")
                output.use { out ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read > 0) out.write(buffer, 0, read)
                    }
                    out.flush()
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val completed = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                val updated = resolver.update(uri, completed, null, null)
                if (updated <= 0) {
                    throw IOException("Failed to finalize MediaStore row for $uri")
                }
            }
            tempOutputFile.delete()
            return uri
        } catch (t: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            throw t
        }
    }

    private fun normalizeDisplayName(displayName: String): String {
        val sanitized = displayName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
        return when {
            sanitized.isEmpty() -> "snapshot_${System.currentTimeMillis()}.mp4"
            sanitized.endsWith(".mp4", ignoreCase = true) -> sanitized
            else -> "$sanitized.mp4"
        }
    }
}
