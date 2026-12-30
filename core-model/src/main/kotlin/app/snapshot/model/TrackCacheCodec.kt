package app.snapshot.model

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Compact streaming binary checkpoint format between Pass 1 (Proxy Analysis) and Pass 2/3.
 *
 * Layout:
 *  - Magic: 4 bytes ("SNPT")
 *  - Version: Int (1)
 *  - VideoMetadata fields
 *  - embeddingDim: Int
 *  - Repeated frame records until EOF:
 *      - ptsUs: Long
 *      - detCount: Int
 *      - For each det:
 *          - trackId: Int, classId: Int, x1..y2: 4 Floats, confidence: Float, hasEmb: Byte (0|1)
 *          - If hasEmb == 1: upper[dim], head[dim], full[dim] as big-endian FP16 shorts
 */
object TrackCacheCodec {
    private const val MAGIC: Int = 0x534E5054 // "SNPT"
    private const val VERSION: Int = 1

    class StreamWriter(
        output: OutputStream,
        metadata: VideoMetadata,
        private val embeddingDim: Int,
    ) : AutoCloseable {
        private val out = DataOutputStream(BufferedOutputStream(output, 16 * 1024))
        private var lastPtsUs: PtsUs = Long.MIN_VALUE

        init {
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            out.writeUTF(metadata.sourceUri)
            out.writeInt(metadata.uprightWidth)
            out.writeInt(metadata.uprightHeight)
            out.writeLong(metadata.durationUs)
            out.writeFloat(metadata.nominalFps)
            out.writeInt(metadata.rotationDegrees)
            out.writeBoolean(metadata.hasAudio)
            out.writeInt(metadata.audioSampleRate)
            out.writeInt(metadata.audioChannelCount)
            out.writeBoolean(metadata.isHdr)
            out.writeInt(metadata.colorTransfer)
            out.writeInt(embeddingDim)
        }

        fun writeFrame(frame: FrameDetections) {
            require(frame.ptsUs > lastPtsUs) {
                "TrackCache requires strictly monotonic ptsUs: ${frame.ptsUs} <= $lastPtsUs"
            }
            lastPtsUs = frame.ptsUs
            out.writeLong(frame.ptsUs)
            out.writeInt(frame.detections.size)
            for (d in frame.detections) {
                out.writeInt(d.trackId)
                out.writeInt(d.classId)
                out.writeFloat(d.box.x1)
                out.writeFloat(d.box.y1)
                out.writeFloat(d.box.x2)
                out.writeFloat(d.box.y2)
                out.writeFloat(d.confidence)
                val emb = d.embedding
                if (emb != null) {
                    require(emb.dim == embeddingDim) { "Expected emb dim $embeddingDim, got ${emb.dim}" }
                    out.writeByte(1)
                    for (s in emb.upperFp16) out.writeShort(s.toInt())
                    for (s in emb.headFp16) out.writeShort(s.toInt())
                    for (s in emb.fullFp16) out.writeShort(s.toInt())
                } else {
                    out.writeByte(0)
                }
            }
        }

        override fun close() {
            out.flush()
            out.close()
        }
    }

    fun writeToFile(file: File, cache: TrackCache) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        StreamWriter(FileOutputStream(tmp), cache.metadata, cache.embeddingDim).use { w ->
            for (frame in cache.frames) {
                w.writeFrame(frame)
            }
        }
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    fun readFromFile(file: File): TrackCache = FileInputStream(file).use { read(it) }

    fun read(input: InputStream): TrackCache {
        val inp = DataInputStream(BufferedInputStream(input, 16 * 1024))
        val magic = inp.readInt()
        require(magic == MAGIC) { "Invalid TrackCache magic: 0x${magic.toString(16)}" }
        val version = inp.readInt()
        require(version == VERSION) { "Unsupported TrackCache version: $version" }

        val metadata = VideoMetadata(
            sourceUri = inp.readUTF(),
            uprightWidth = inp.readInt(),
            uprightHeight = inp.readInt(),
            durationUs = inp.readLong(),
            nominalFps = inp.readFloat(),
            rotationDegrees = inp.readInt(),
            hasAudio = inp.readBoolean(),
            audioSampleRate = inp.readInt(),
            audioChannelCount = inp.readInt(),
            isHdr = inp.readBoolean(),
            colorTransfer = inp.readInt(),
        )
        val embDim = inp.readInt()
        val frames = ArrayList<FrameDetections>(512)
        var lastPtsUs = Long.MIN_VALUE

        while (true) {
            val ptsUs = try {
                inp.readLong()
            } catch (_: EOFException) {
                break
            }
            require(ptsUs > lastPtsUs) { "Corrupt TrackCache: non-monotonic ptsUs $ptsUs <= $lastPtsUs" }
            lastPtsUs = ptsUs

            val detCount = inp.readInt()
            require(detCount in 0..2048) { "Corrupt TrackCache: unreasonable detCount=$detCount" }
            val dets = ArrayList<Detection>(detCount)
            for (i in 0 until detCount) {
                val trackId = inp.readInt()
                val classId = inp.readInt()
                val x1 = inp.readFloat()
                val y1 = inp.readFloat()
                val x2 = inp.readFloat()
                val y2 = inp.readFloat()
                val conf = inp.readFloat()
                val hasEmb = inp.readByte().toInt() != 0
                val emb = if (hasEmb) {
                    val u = ShortArray(embDim) { inp.readShort() }
                    val h = ShortArray(embDim) { inp.readShort() }
                    val f = ShortArray(embDim) { inp.readShort() }
                    EmbeddingTriplet(embDim, u, h, f)
                } else {
                    null
                }
                dets.add(Detection(trackId, classId, BoxPx(x1, y1, x2, y2), conf, emb))
            }
            frames.add(FrameDetections(ptsUs, dets))
        }
        return TrackCache(metadata, embDim, frames)
    }
}
