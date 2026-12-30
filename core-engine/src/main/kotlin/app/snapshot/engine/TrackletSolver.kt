package app.snapshot.engine

import app.snapshot.model.AnomalyKind
import app.snapshot.model.BoxPx
import app.snapshot.model.ConfidenceAnomaly
import app.snapshot.model.Detection
import app.snapshot.model.EmbeddingTriplet
import app.snapshot.model.Float16
import app.snapshot.model.FrameDetections
import app.snapshot.model.PipelineConfig
import app.snapshot.model.SolvedTrack
import app.snapshot.model.TargetAnchor
import app.snapshot.model.TargetTrackSolver
import app.snapshot.model.TrackCache

/**
 * Deterministic Pass-2 tracklet linker and mutual-exclusion deep Re-ID solver.
 *
 * Builds tracklets from cached Pass-1 detections, seeds positive identity tracklets from user
 * [TargetAnchor]s (single or multi-anchor), bans overlapping distinct identities (mutual
 * exclusion), rejects partial-body double-box fragments, and greedily links re-entered target
 * tracklets using FP16 triplet embedding galleries.
 */
class TrackletSolver : TargetTrackSolver {

    override fun solve(
        cache: TrackCache,
        anchors: List<TargetAnchor>,
        config: PipelineConfig,
    ): SolvedTrack {
        val frames = cache.frames
        val frameCount = frames.size
        val outBoxes = arrayOfNulls<BoxPx>(frameCount)
        val outConfidences = FloatArray(frameCount)

        if (frameCount == 0) {
            return SolvedTrack(
                ptsUs = LongArray(0),
                boxes = emptyList(),
                confidences = FloatArray(0),
                anomalies = emptyList(),
            )
        }

        val anchorClassIds = HashSet<Int>()
        for (anchor in anchors) {
            val classId = anchor.classId
            if (classId != null) anchorClassIds.add(classId)
        }
        val filterByClass = anchorClassIds.isNotEmpty()

        val activeByTrackId = HashMap<Int, Tracklet>()
        val allTracklets = ArrayList<Tracklet>()

        for (frameIndex in 0 until frameCount) {
            val frame = frames[frameIndex]
            for (detection in frame.detections) {
                if (filterByClass && detection.classId !in anchorClassIds) continue
                val trackId = detection.trackId
                val existing = if (trackId < 0) null else activeByTrackId[trackId]
                val sameFrameDuplicate = existing != null &&
                    existing.entries.isNotEmpty() &&
                    existing.entries.last().frameIndex == frameIndex
                val startNew = trackId < 0 ||
                    existing == null ||
                    existing.entries.isEmpty() ||
                    sameFrameDuplicate ||
                    shouldSplit(existing.entries.last(), detection, frameIndex, frame.ptsUs)
                val tracklet = if (startNew) {
                    val created = Tracklet()
                    allTracklets.add(created)
                    if (trackId >= 0 && !sameFrameDuplicate) activeByTrackId[trackId] = created
                    created
                } else {
                    existing!!
                }
                tracklet.add(
                    TrackletEntry(
                        frameIndex = frameIndex,
                        ptsUs = frame.ptsUs,
                        box = detection.box,
                        confidence = detection.confidence,
                        embedding = detection.embedding,
                    ),
                )
            }
        }

        val srcW = cache.metadata.uprightWidth
        val srcH = cache.metadata.uprightHeight
        val usableTracklets = ArrayList<Tracklet>(allTracklets.size)
        for (tracklet in allTracklets) {
            var allEdgeSlivers = true
            for (entry in tracklet.entries) {
                if (!(entry.box.isEdgeClipped(srcW, srcH) && entry.box.aspectRatio < EDGE_SLIVER_MAX_ASPECT)) {
                    allEdgeSlivers = false
                    break
                }
            }
            if (!allEdgeSlivers) usableTracklets.add(tracklet)
        }

        val positives = LinkedHashSet<Tracklet>()
        val injections = ArrayList<AnchorInjection>()

        for (anchor in anchors) {
            val frameIndex = nearestFrameIndex(frames, anchor.ptsUs)
            var bestTracklet: Tracklet? = null
            var bestIou = ANCHOR_MIN_IOU
            for (tracklet in usableTracklets) {
                val entry = tracklet.byFrame[frameIndex] ?: continue
                val iou = BoxPx.iou(anchor.box, entry.box)
                if (iou > bestIou) {
                    bestIou = iou
                    bestTracklet = tracklet
                }
            }
            if (bestTracklet != null) {
                positives.add(bestTracklet)
            } else {
                injections.add(AnchorInjection(frameIndex, anchor.box))
            }
        }

        for (tracklet in positives) {
            writeTracklet(tracklet, outBoxes, outConfidences)
        }
        for (injection in injections) {
            outBoxes[injection.frameIndex] = injection.box
            outConfidences[injection.frameIndex] = 1f
        }

        val pending = ArrayList<Tracklet>()
        for (tracklet in usableTracklets) {
            if (tracklet !in positives) pending.add(tracklet)
        }
        val rejectedFragments = HashSet<Tracklet>()
        val linkedTracklets = ArrayList<LinkResult>()

        while (pending.isNotEmpty()) {
            val positiveList = positives.toList()
            val banned = ArrayList<Tracklet>()
            for (tracklet in usableTracklets) {
                if (tracklet in positives) continue
                if (isBanned(tracklet, positiveList)) banned.add(tracklet)
            }
            val bannedSet = HashSet<Tracklet>(banned.size)
            bannedSet.addAll(banned)

            pending.removeAll { it in bannedSet || it in rejectedFragments }
            if (pending.isEmpty()) break

            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val candidate = iterator.next()
                if (isContainedFragment(candidate, banned)) {
                    rejectedFragments.add(candidate)
                    iterator.remove()
                }
            }
            if (pending.isEmpty()) break

            val gallery = buildGallery(positiveList)
            val negativeGalleries = buildNegativeGalleries(banned)

            var bestEvaluation: CandidateEvaluation? = null
            for (candidate in pending) {
                val evaluation = evaluateCandidate(
                    candidate = candidate,
                    gallery = gallery,
                    negativeGalleries = negativeGalleries,
                    positives = positiveList,
                    config = config,
                )
                if (evaluation.accepted && (bestEvaluation == null || evaluation.score > bestEvaluation.score)) {
                    bestEvaluation = evaluation
                }
            }

            val chosen = bestEvaluation ?: break
            val chosenTracklet = chosen.tracklet
            positives.add(chosenTracklet)
            pending.remove(chosenTracklet)
            writeTracklet(chosenTracklet, outBoxes, outConfidences)
            linkedTracklets.add(
                LinkResult(
                    tracklet = chosenTracklet,
                    posComb = chosen.posComb,
                    margin = chosen.margin,
                    hasNegGroups = chosen.hasNegGroups,
                ),
            )
        }

        val finalPositiveList = positives.toList()
        val finalBanned = ArrayList<Tracklet>()
        for (tracklet in usableTracklets) {
            if (tracklet in positives) continue
            if (isBanned(tracklet, finalPositiveList)) finalBanned.add(tracklet)
        }

        val rawAnomalies = ArrayList<ConfidenceAnomaly>()

        for (link in linkedTracklets) {
            val lowConfidence = link.posComb < config.reidThreshold + LOW_CONF_REID_MARGIN ||
                (link.hasNegGroups && link.margin < LOW_CONF_NEG_MARGIN)
            if (lowConfidence && link.tracklet.entries.isNotEmpty()) {
                rawAnomalies.add(
                    ConfidenceAnomaly(
                        ptsUs = link.tracklet.entries.first().ptsUs,
                        kind = AnomalyKind.LOW_CONFIDENCE_RELINK,
                        label = "Low-confidence re-link",
                        confidence = link.posComb.coerceIn(0f, 1f),
                    ),
                )
            }
        }

        val frameDurationUs = medianFrameDeltaUs(frames)
        var i = 0
        while (i < frameCount) {
            if (outBoxes[i] == null) {
                i++
                continue
            }
            var runEnd = i
            while (runEnd + 1 < frameCount && outBoxes[runEnd + 1] != null) {
                runEnd++
            }
            var nextPresent = runEnd + 1
            while (nextPresent < frameCount && outBoxes[nextPresent] == null) {
                nextPresent++
            }
            if (nextPresent > runEnd + 1) {
                val firstAbsentIndex = runEnd + 1
                val firstAbsentPtsUs = frames[firstAbsentIndex].ptsUs
                val absentEndPtsUs = if (nextPresent < frameCount) {
                    frames[nextPresent].ptsUs
                } else {
                    frames.last().ptsUs + frameDurationUs
                }
                val absentDurationUs = absentEndPtsUs - firstAbsentPtsUs
                if (absentDurationUs >= LEFT_FRAME_MIN_ABSENCE_US) {
                    rawAnomalies.add(
                        ConfidenceAnomaly(
                            ptsUs = firstAbsentPtsUs,
                            kind = AnomalyKind.TARGET_LEFT_FRAME,
                            label = "Target left frame",
                            confidence = outConfidences[runEnd].coerceIn(0f, 1f),
                        ),
                    )
                }
            }
            i = nextPresent
        }

        for (frameIndex in 0 until frameCount) {
            val targetBox = outBoxes[frameIndex] ?: continue
            var bestIou = 0f
            for (distractor in finalBanned) {
                val entry = distractor.byFrame[frameIndex] ?: continue
                val iou = BoxPx.iou(targetBox, entry.box)
                if (iou >= CROSSOVER_MIN_IOU && iou > bestIou) {
                    bestIou = iou
                }
            }
            if (bestIou >= CROSSOVER_MIN_IOU) {
                rawAnomalies.add(
                    ConfidenceAnomaly(
                        ptsUs = frames[frameIndex].ptsUs,
                        kind = AnomalyKind.NEARBY_CROSSOVER,
                        label = "Nearby crossover",
                        confidence = bestIou.coerceIn(0f, 1f),
                    ),
                )
            }
        }

        val anomalies = deduplicateAnomalies(rawAnomalies)
        val ptsUs = LongArray(frameCount) { frames[it].ptsUs }
        return SolvedTrack(
            ptsUs = ptsUs,
            boxes = outBoxes.toList(),
            confidences = outConfidences,
            anomalies = anomalies,
        )
    }

    private fun shouldSplit(
        previous: TrackletEntry,
        detection: Detection,
        frameIndex: Int,
        ptsUs: Long,
    ): Boolean {
        if (previous.frameIndex == frameIndex) return true
        if (ptsUs - previous.ptsUs > SPLIT_GAP_US) return true
        if (BoxPx.iou(previous.box, detection.box) < SPLIT_MIN_IOU &&
            BoxPx.containment(previous.box, detection.box) < SPLIT_MIN_CONTAINMENT
        ) {
            return true
        }
        return false
    }

    private fun nearestFrameIndex(frames: List<FrameDetections>, ptsUs: Long): Int {
        var lo = 0
        var hi = frames.size - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (frames[mid].ptsUs < ptsUs) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        if (lo == 0) return 0
        val left = frames[lo - 1]
        val right = frames[lo]
        val leftDiff = if (left.ptsUs >= ptsUs) left.ptsUs - ptsUs else ptsUs - left.ptsUs
        val rightDiff = if (right.ptsUs >= ptsUs) right.ptsUs - ptsUs else ptsUs - right.ptsUs
        return if (leftDiff <= rightDiff) lo - 1 else lo
    }

    private fun writeTracklet(
        tracklet: Tracklet,
        outBoxes: Array<BoxPx?>,
        outConfidences: FloatArray,
    ) {
        for (entry in tracklet.entries) {
            if (outBoxes[entry.frameIndex] == null) {
                outBoxes[entry.frameIndex] = entry.box
                outConfidences[entry.frameIndex] = entry.confidence
            }
        }
    }

    private fun isBanned(candidate: Tracklet, positives: List<Tracklet>): Boolean {
        for (positive in positives) {
            val minOverlap = if (positive.entries.size >= 6) 2 else 1
            var distinctOverlaps = 0
            for (entry in candidate.entries) {
                val positiveEntry = positive.byFrame[entry.frameIndex] ?: continue
                if (BoxPx.iou(positiveEntry.box, entry.box) < DISTINCT_MAX_IOU &&
                    BoxPx.containment(positiveEntry.box, entry.box) < DISTINCT_MAX_CONTAINMENT
                ) {
                    distinctOverlaps++
                    if (distinctOverlaps >= minOverlap) return true
                }
            }
        }
        return false
    }

    private fun isContainedFragment(candidate: Tracklet, banned: List<Tracklet>): Boolean {
        val size = candidate.entries.size
        if (size == 0 || size > FRAGMENT_MAX_ENTRIES) return false
        var containedCount = 0
        for (entry in candidate.entries) {
            for (distractor in banned) {
                if (distractor === candidate) continue
                val distractorEntry = distractor.byFrame[entry.frameIndex] ?: continue
                if (BoxPx.containment(entry.box, distractorEntry.box) >= FRAGMENT_CONTAINMENT) {
                    containedCount++
                    break
                }
            }
        }
        return containedCount * 5 >= size * 3
    }

    private fun buildGallery(positiveTracklets: List<Tracklet>): List<EmbeddingTriplet> {
        val combined = ArrayList<EmbeddingTriplet>()
        for (tracklet in positiveTracklets) {
            if (tracklet.embeddings.isEmpty()) continue
            combined.addAll(sampleEvenly(tracklet.embeddings, GALLERY_PER_TRACKLET))
        }
        return sampleEvenly(combined, GALLERY_MAX)
    }

    private fun buildNegativeGalleries(banned: List<Tracklet>): List<List<EmbeddingTriplet>> {
        val galleries = ArrayList<List<EmbeddingTriplet>>()
        for (tracklet in banned) {
            if (tracklet.entries.size < MIN_NEGATIVE_GALLERY_ENTRIES) continue
            if (tracklet.embeddings.isEmpty()) continue
            val gallery = sampleEvenly(tracklet.embeddings, GALLERY_PER_TRACKLET)
            if (gallery.isNotEmpty()) galleries.add(gallery)
        }
        return galleries
    }

    private fun sampleEvenly(
        embeddings: List<EmbeddingTriplet>,
        maxCount: Int,
    ): List<EmbeddingTriplet> {
        val size = embeddings.size
        if (size <= maxCount) return embeddings
        if (maxCount <= 0) return emptyList()
        if (maxCount == 1) return listOf(embeddings[size / 2])
        val sampled = ArrayList<EmbeddingTriplet>(maxCount)
        for (i in 0 until maxCount) {
            val index = ((i.toLong() * (size - 1)) / (maxCount - 1)).toInt()
            sampled.add(embeddings[index])
        }
        return sampled
    }

    private fun evaluateCandidate(
        candidate: Tracklet,
        gallery: List<EmbeddingTriplet>,
        negativeGalleries: List<List<EmbeddingTriplet>>,
        positives: List<Tracklet>,
        config: PipelineConfig,
    ): CandidateEvaluation {
        val candidateEmbeddings = candidate.embeddings
        val posComb = groupSimilarity(gallery, candidateEmbeddings, upperOnly = false)
        val posUpper = groupSimilarity(gallery, candidateEmbeddings, upperOnly = true)

        var negSim = 0f
        for (negativeGallery in negativeGalleries) {
            val sim = groupSimilarity(negativeGallery, candidateEmbeddings, upperOnly = false)
            if (sim > negSim) negSim = sim
        }
        val hasNegGroups = negativeGalleries.isNotEmpty()
        val margin = if (hasNegGroups) posComb - negSim else posComb

        val threshold = config.reidThreshold
        val strongMatch = posComb >= threshold && (!hasNegGroups || margin >= STRONG_MIN_MARGIN)

        val occludedHeadMatch = hasNegGroups &&
            posUpper >= threshold + OCCLUDED_UPPER_MARGIN &&
            margin >= OCCLUDED_MIN_MARGIN &&
            candidate.entries.size >= OCCLUDED_MIN_ENTRIES

        val nearContinuation = isNearContinuation(candidate, positives) &&
            posComb >= maxOf(NEAR_CONT_MIN_POS_FLOOR, threshold - NEAR_CONT_POS_OFFSET) &&
            (!hasNegGroups || margin >= NEAR_CONT_MIN_MARGIN)

        val accepted = strongMatch || occludedHeadMatch || nearContinuation
        var score = posComb
        if (candidate.entries.size >= LONG_TRACKLET_MIN_ENTRIES) score += LONG_TRACKLET_BONUS
        if (nearContinuation) score += NEAR_CONT_BONUS
        if (margin >= HIGH_MARGIN_BONUS_THRESHOLD) score += HIGH_MARGIN_BONUS

        return CandidateEvaluation(
            tracklet = candidate,
            posComb = posComb,
            margin = margin,
            hasNegGroups = hasNegGroups,
            score = score,
            accepted = accepted,
        )
    }

    private fun isNearContinuation(candidate: Tracklet, positives: List<Tracklet>): Boolean {
        if (candidate.entries.isEmpty()) return false
        val candidateFirst = candidate.entries.first()
        val candidateLast = candidate.entries.last()
        for (positive in positives) {
            if (positive.entries.isEmpty()) continue
            val positiveFirst = positive.entries.first()
            val positiveLast = positive.entries.last()
            if (positiveLast.ptsUs < candidateFirst.ptsUs) {
                val gapUs = candidateFirst.ptsUs - positiveLast.ptsUs
                if (gapUs in 1L..NEAR_CONT_GAP_US &&
                    BoxPx.iou(positiveLast.box, candidateFirst.box) > NEAR_CONT_MIN_IOU
                ) {
                    return true
                }
            } else if (candidateLast.ptsUs < positiveFirst.ptsUs) {
                val gapUs = positiveFirst.ptsUs - candidateLast.ptsUs
                if (gapUs in 1L..NEAR_CONT_GAP_US &&
                    BoxPx.iou(candidateLast.box, positiveFirst.box) > NEAR_CONT_MIN_IOU
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun groupSimilarity(
        refGallery: List<EmbeddingTriplet>,
        candidateEmbeddings: List<EmbeddingTriplet>,
        upperOnly: Boolean,
    ): Float {
        if (refGallery.isEmpty() || candidateEmbeddings.isEmpty()) return 0f
        val bestScores = FloatArray(candidateEmbeddings.size)
        for (ci in candidateEmbeddings.indices) {
            val candidate = candidateEmbeddings[ci]
            var best = -Float.MAX_VALUE
            for (gi in refGallery.indices) {
                val ref = refGallery[gi]
                val score = if (upperOnly) {
                    if (ref.dim != candidate.dim) 0f else Float16.dotFp16(ref.upperFp16, candidate.upperFp16)
                } else {
                    combinedDot(ref, candidate)
                }
                if (score > best) best = score
            }
            bestScores[ci] = best
        }
        return percentile75(bestScores)
    }

    private fun combinedDot(a: EmbeddingTriplet, b: EmbeddingTriplet): Float {
        if (a.dim != b.dim) return 0f
        val upper = Float16.dotFp16(a.upperFp16, b.upperFp16)
        val head = Float16.dotFp16(a.headFp16, b.headFp16)
        val full = Float16.dotFp16(a.fullFp16, b.fullFp16)
        return UPPER_WEIGHT * upper + HEAD_WEIGHT * head + FULL_WEIGHT * full
    }

    private fun percentile75(values: FloatArray): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.copyOf()
        sorted.sort()
        val index = ((sorted.size * 3 + 3) / 4 - 1).coerceIn(0, sorted.size - 1)
        return sorted[index]
    }

    private fun medianFrameDeltaUs(frames: List<FrameDetections>): Long {
        if (frames.size < 2) return DEFAULT_FRAME_DURATION_US
        val deltas = ArrayList<Long>(frames.size - 1)
        for (i in 1 until frames.size) {
            val delta = frames[i].ptsUs - frames[i - 1].ptsUs
            if (delta > 0L) deltas.add(delta)
        }
        if (deltas.isEmpty()) return DEFAULT_FRAME_DURATION_US
        deltas.sort()
        val mid = deltas.size / 2
        return if (deltas.size % 2 == 1) {
            deltas[mid]
        } else {
            (deltas[mid - 1] + deltas[mid]) / 2L
        }
    }

    private fun deduplicateAnomalies(raw: List<ConfidenceAnomaly>): List<ConfidenceAnomaly> {
        if (raw.isEmpty()) return emptyList()
        val sorted = raw.sortedWith(
            compareBy<ConfidenceAnomaly> { it.ptsUs }.thenBy { it.kind.ordinal },
        )
        val lastByKind = arrayOfNulls<Long>(AnomalyKind.entries.size)
        val deduplicated = ArrayList<ConfidenceAnomaly>()
        for (anomaly in sorted) {
            val lastPtsUs = lastByKind[anomaly.kind.ordinal]
            if (lastPtsUs == null || anomaly.ptsUs - lastPtsUs >= ANOMALY_DEDUP_WINDOW_US) {
                deduplicated.add(anomaly)
                lastByKind[anomaly.kind.ordinal] = anomaly.ptsUs
            }
        }
        return deduplicated
    }

    private data class TrackletEntry(
        val frameIndex: Int,
        val ptsUs: Long,
        val box: BoxPx,
        val confidence: Float,
        val embedding: EmbeddingTriplet?,
    )

    private class Tracklet {
        val entries: MutableList<TrackletEntry> = ArrayList()
        val byFrame: HashMap<Int, TrackletEntry> = HashMap()
        val embeddings: MutableList<EmbeddingTriplet> = ArrayList()

        fun add(entry: TrackletEntry) {
            entries.add(entry)
            byFrame[entry.frameIndex] = entry
            val embedding = entry.embedding
            if (embedding != null) embeddings.add(embedding)
        }
    }

    private data class AnchorInjection(val frameIndex: Int, val box: BoxPx)

    private data class LinkResult(
        val tracklet: Tracklet,
        val posComb: Float,
        val margin: Float,
        val hasNegGroups: Boolean,
    )

    private data class CandidateEvaluation(
        val tracklet: Tracklet,
        val posComb: Float,
        val margin: Float,
        val hasNegGroups: Boolean,
        val score: Float,
        val accepted: Boolean,
    )

    private companion object {
        const val SPLIT_GAP_US: Long = 350_000L
        const val SPLIT_MIN_IOU: Float = 0.15f
        const val SPLIT_MIN_CONTAINMENT: Float = 0.50f
        const val EDGE_SLIVER_MAX_ASPECT: Float = 0.22f

        const val ANCHOR_MIN_IOU: Float = 0.15f

        const val DISTINCT_MAX_IOU: Float = 0.45f
        const val DISTINCT_MAX_CONTAINMENT: Float = 0.65f

        const val FRAGMENT_MAX_ENTRIES: Int = 20
        const val FRAGMENT_CONTAINMENT: Float = 0.65f

        const val GALLERY_MAX: Int = 28
        const val GALLERY_PER_TRACKLET: Int = 12
        const val MIN_NEGATIVE_GALLERY_ENTRIES: Int = 3

        const val UPPER_WEIGHT: Float = 0.55f
        const val HEAD_WEIGHT: Float = 0.30f
        const val FULL_WEIGHT: Float = 0.15f

        const val STRONG_MIN_MARGIN: Float = 0.06f
        const val OCCLUDED_UPPER_MARGIN: Float = 0.02f
        const val OCCLUDED_MIN_MARGIN: Float = 0.10f
        const val OCCLUDED_MIN_ENTRIES: Int = 5

        const val NEAR_CONT_GAP_US: Long = 180_000L
        const val NEAR_CONT_MIN_IOU: Float = 0.35f
        const val NEAR_CONT_MIN_POS_FLOOR: Float = 0.45f
        const val NEAR_CONT_POS_OFFSET: Float = 0.14f
        const val NEAR_CONT_MIN_MARGIN: Float = 0.03f

        const val LONG_TRACKLET_MIN_ENTRIES: Int = 20
        const val LONG_TRACKLET_BONUS: Float = 0.04f
        const val NEAR_CONT_BONUS: Float = 0.06f
        const val HIGH_MARGIN_BONUS_THRESHOLD: Float = 0.12f
        const val HIGH_MARGIN_BONUS: Float = 0.05f

        const val LOW_CONF_REID_MARGIN: Float = 0.05f
        const val LOW_CONF_NEG_MARGIN: Float = 0.10f

        const val LEFT_FRAME_MIN_ABSENCE_US: Long = 400_000L
        const val CROSSOVER_MIN_IOU: Float = 0.25f
        const val ANOMALY_DEDUP_WINDOW_US: Long = 1_000_000L
        const val DEFAULT_FRAME_DURATION_US: Long = 33_333L
    }
}
