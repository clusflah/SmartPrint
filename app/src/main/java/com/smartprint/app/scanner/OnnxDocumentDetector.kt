package com.smartprint.app.scanner

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import com.smartprint.app.model.DocumentQuad
import com.smartprint.app.model.NormalizedPoint
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class DetectionEngine {
    ENGINE_ONNX,
    ENGINE_CV_FALLBACK,
    NONE
}

data class DocumentDetectionResult(
    val quad: DocumentQuad?,
    val engine: DetectionEngine,
    val confidence: Float = 0f,
    val inferenceMs: Long = 0L,
    val detail: String = ""
)

data class HeatmapDecodeResult(
    val quad: DocumentQuad?,
    val cornerConfidences: FloatArray,
    val minConfidence: Float,
    val meanConfidence: Float,
    val rejectReason: String? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HeatmapDecodeResult) return false
        return quad == other.quad &&
            cornerConfidences.contentEquals(other.cornerConfidences) &&
            minConfidence == other.minConfidence &&
            meanConfidence == other.meanConfidence &&
            rejectReason == other.rejectReason
    }

    override fun hashCode(): Int {
        var result = quad?.hashCode() ?: 0
        result = 31 * result + cornerConfidences.contentHashCode()
        result = 31 * result + minConfidence.hashCode()
        result = 31 * result + meanConfidence.hashCode()
        result = 31 * result + (rejectReason?.hashCode() ?: 0)
        return result
    }
}

/**
 * Pure-JVM testable ONNX Runtime wrapper for DocAligner LCNet100 (`docaligner_lcnet100.onnx`).
 *
 * Strictly free of Android Framework / android.util.Log calls so unit tests can run
 * real ONNX inference directly on JVM with `com.microsoft.onnxruntime:onnxruntime`.
 */
class OnnxDocumentModel private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession
) : AutoCloseable {

    private val sessionLock = Any()
    @Volatile
    private var closed = false

    private val inputName: String = run {
        val names = session.inputNames
        if (names.contains(INPUT_NAME)) INPUT_NAME else (names.firstOrNull() ?: INPUT_NAME)
    }

    /**
     * Runs a single unpadded DocAligner LCNet100 forward pass on an ARGB_8888 pixel array.
     */
    private fun inferRawSingle(
        argb: IntArray,
        width: Int,
        height: Int,
        heatmapThreshold: Float = DEFAULT_HEATMAP_THRESHOLD,
        minCornerPeak: Float = DEFAULT_MIN_CORNER_PEAK,
        checkFullPageGuard: Boolean = true
    ): DocumentDetectionResult {
        if (width < 16 || height < 16 || argb.size < width * height) {
            return DocumentDetectionResult(
                quad = null,
                engine = DetectionEngine.NONE,
                detail = "Invalid input dimensions: ${width}x${height}"
            )
        }

        val startNs = System.nanoTime()
        fun elapsedMs(): Long = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

        val inputNchw = preprocessArgbToBgrNchw(argb, width, height, INPUT_SIZE, INPUT_SIZE)
        val inputShape = longArrayOf(1L, 3L, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())

        val heatmapArray: FloatArray
        val channels: Int
        val hmH: Int
        val hmW: Int

        synchronized(sessionLock) {
            if (closed) {
                return DocumentDetectionResult(
                    quad = null,
                    engine = DetectionEngine.NONE,
                    inferenceMs = elapsedMs(),
                    detail = "ONNX session is closed"
                )
            }

            OnnxTensor.createTensor(env, FloatBuffer.wrap(inputNchw), inputShape).use { inputTensor ->
                session.run(mapOf(inputName to inputTensor)).use { result ->
                    val opt = result.get(OUTPUT_NAME)
                    val outputVal = if (opt.isPresent) opt.get() else result[0]
                    val outputTensor = outputVal as? OnnxTensor
                        ?: return DocumentDetectionResult(
                            quad = null,
                            engine = DetectionEngine.NONE,
                            inferenceMs = elapsedMs(),
                            detail = "Unexpected ONNX output type: ${outputVal?.javaClass?.simpleName}"
                        )

                    val shape = outputTensor.info.shape
                    if (shape.size != 4 || shape[1] < 4L || shape[2] <= 0L || shape[3] <= 0L) {
                        return DocumentDetectionResult(
                            quad = null,
                            engine = DetectionEngine.NONE,
                            inferenceMs = elapsedMs(),
                            detail = "Unexpected heatmap shape: ${shape.contentToString()}"
                        )
                    }

                    channels = shape[1].toInt()
                    hmH = shape[2].toInt()
                    hmW = shape[3].toInt()

                    val fb = outputTensor.floatBuffer
                        ?: return DocumentDetectionResult(
                            quad = null,
                            engine = DetectionEngine.NONE,
                            inferenceMs = elapsedMs(),
                            detail = "Output tensor does not expose a FloatBuffer"
                        )
                    val dup = fb.duplicate()
                    dup.rewind()
                    val required = channels * hmH * hmW
                    if (dup.remaining() < required) {
                        return DocumentDetectionResult(
                            quad = null,
                            engine = DetectionEngine.NONE,
                            inferenceMs = elapsedMs(),
                            detail = "Heatmap buffer underflow: ${dup.remaining()} < $required"
                        )
                    }
                    heatmapArray = FloatArray(required)
                    dup.get(heatmapArray)
                }
            }
        }

        val decoded = decodeHeatmapToQuad(
            heatmap = heatmapArray,
            channels = channels,
            hmH = hmH,
            hmW = hmW,
            threshold = heatmapThreshold,
            minCornerPeak = minCornerPeak
        )

        val quad = decoded.quad
            ?: return DocumentDetectionResult(
                quad = null,
                engine = DetectionEngine.NONE,
                confidence = decoded.minConfidence,
                inferenceMs = elapsedMs(),
                detail = decoded.rejectReason ?: "Heatmap decode rejected"
            )

        if (checkFullPageGuard && quad.isFullPage(0.008f) && !hasVisibleOuterBorder(argb, width, height)) {
            return DocumentDetectionResult(
                quad = null,
                engine = DetectionEngine.NONE,
                confidence = decoded.meanConfidence,
                inferenceMs = elapsedMs(),
                detail = "FULL_FRAME_NO_BORDER"
            )
        }

        return DocumentDetectionResult(
            quad = quad,
            engine = DetectionEngine.ENGINE_ONNX,
            confidence = decoded.meanConfidence,
            inferenceMs = elapsedMs(),
            detail = "ONNX ok (min=${"%.2f".format(decoded.minConfidence)}, mean=${"%.2f".format(decoded.meanConfidence)})"
        )
    }

    /**
     * Runs DocAligner inference on a virtual background-padded canvas (default 15% per side)
     * and maps corners back into original [0..1] coordinates. Prevents near-edge paper corners
     * from collapsing onto interior printed certificate borders.
     */
    fun detectPaddedFromArgb(
        argb: IntArray,
        width: Int,
        height: Int,
        padRatio: Float = DEFAULT_BORDER_PAD_RATIO,
        bgColor: Int? = null,
        heatmapThreshold: Float = DEFAULT_HEATMAP_THRESHOLD,
        minCornerPeak: Float = DEFAULT_MIN_CORNER_PEAK
    ): DocumentDetectionResult {
        if (width < 16 || height < 16 || argb.size < width * height) {
            return DocumentDetectionResult(null, DetectionEngine.NONE, detail = "Invalid input dimensions: ${width}x${height}")
        }
        val fillCol = bgColor ?: sampleDarkBorderColorArgb(argb, width, height).second
        val (paddedArgb, padW, padH, padX, padY) = padArgbWithBorder(argb, width, height, padRatio, fillCol)
        val raw = inferRawSingle(
            argb = paddedArgb,
            width = padW,
            height = padH,
            heatmapThreshold = heatmapThreshold,
            minCornerPeak = minCornerPeak,
            checkFullPageGuard = false
        )
        val q = raw.quad ?: return raw.copy(detail = "PADDED_${raw.detail}")

        val unpadded = DocumentRectifier.orderPointsClockwise(
            q.asList().map { pt ->
                NormalizedPoint(
                    ((pt.x * padW - padX) / width.toFloat()),
                    ((pt.y * padH - padY) / height.toFloat())
                ).clamped()
            }
        )
        if (!isValidDetectedQuad(unpadded)) {
            return DocumentDetectionResult(
                quad = null,
                engine = DetectionEngine.NONE,
                confidence = raw.confidence,
                inferenceMs = raw.inferenceMs,
                detail = "PADDED_GEOMETRY_REJECTED"
            )
        }
        if (unpadded.isFullPage(0.008f) && !hasVisibleOuterBorder(argb, width, height)) {
            return DocumentDetectionResult(
                quad = null,
                engine = DetectionEngine.NONE,
                confidence = raw.confidence,
                inferenceMs = raw.inferenceMs,
                detail = "FULL_FRAME_NO_BORDER"
            )
        }
        return DocumentDetectionResult(
            quad = unpadded,
            engine = DetectionEngine.ENGINE_ONNX,
            confidence = raw.confidence,
            inferenceMs = raw.inferenceMs,
            detail = "ONNX+Pad ok (mean=${"%.2f".format(raw.confidence)})"
        )
    }

    /**
     * Generates ONNX candidate quads (raw unpadded, margin-guarded raw, and dark-border padded)
     * for hybrid spatial IoU arbitration.
     */
    fun detectCandidatesFromArgb(
        argb: IntArray,
        width: Int,
        height: Int,
        tryPadded: Boolean? = null,
        heatmapThreshold: Float = DEFAULT_HEATMAP_THRESHOLD,
        minCornerPeak: Float = DEFAULT_MIN_CORNER_PEAK
    ): List<DocumentDetectionResult> {
        val raw = inferRawSingle(argb, width, height, heatmapThreshold, minCornerPeak, checkFullPageGuard = true)
        val out = ArrayList<DocumentDetectionResult>(3)
        out.add(raw)

        // Margin-guarded variant of raw quad (for non-skewed interior printed line snaps)
        val rawQuad = raw.quad
        if (rawQuad != null) {
            val guarded = refineQuadAgainstInteriorPrintedLines(rawQuad, argb, width, height)
            if (guarded != rawQuad && !(guarded.isFullPage(0.008f) && !hasVisibleOuterBorder(argb, width, height))) {
                out.add(
                    raw.copy(
                        quad = guarded,
                        detail = "${raw.detail.removeSuffix(")")}, margin-guarded)"
                    )
                )
            }
        }

        val (hasBorder, bgCol) = sampleDarkBorderColorArgb(argb, width, height)
        val needPad = when {
            tryPadded != null -> tryPadded && hasBorder
            else -> hasBorder
        } || (raw.quad == null && hasBorder)

        if (needPad) {
            out.add(
                detectPaddedFromArgb(
                    argb = argb,
                    width = width,
                    height = height,
                    padRatio = DEFAULT_BORDER_PAD_RATIO,
                    bgColor = bgCol,
                    heatmapThreshold = heatmapThreshold,
                    minCornerPeak = minCornerPeak
                )
            )
        }
        return out
    }

    /**
     * Runs DocAligner LCNet100 inference directly on an ARGB_8888 pixel array.
     */
    fun detectFromArgb(
        argb: IntArray,
        width: Int,
        height: Int,
        heatmapThreshold: Float = DEFAULT_HEATMAP_THRESHOLD,
        minCornerPeak: Float = DEFAULT_MIN_CORNER_PEAK
    ): DocumentDetectionResult {
        val candidates = detectCandidatesFromArgb(argb, width, height, null, heatmapThreshold, minCornerPeak)
        val raw = candidates[0]
        val padded = candidates.lastOrNull { it.detail.startsWith("ONNX+Pad") && it.quad != null }
        val guarded = candidates.firstOrNull { it.detail.contains("margin-guarded") && it.quad != null }

        if (padded != null && padded.quad != null) {
            val baseQuad = raw.quad
            if (baseQuad == null ||
                ((padded.quad.area() - baseQuad.area()) >= 0.08f && padded.confidence >= raw.confidence - 0.05f)
            ) {
                return padded
            }
        }
        return guarded ?: raw
    }

    override fun close() {
        synchronized(sessionLock) {
            if (!closed) {
                closed = true
                runCatching { session.close() }
            }
        }
    }

    companion object {
        const val MODEL_ASSET_PATH = "models/docaligner_lcnet100.onnx"
        const val INPUT_NAME = "img"
        const val OUTPUT_NAME = "heatmap"
        const val INPUT_SIZE = 256
        const val DEFAULT_HEATMAP_THRESHOLD = 0.25f
        const val DEFAULT_MIN_CORNER_PEAK = 0.30f
        const val DEFAULT_BORDER_PAD_RATIO = 0.15f

        fun defaultThreadCount(): Int {
            val cpus = Runtime.getRuntime().availableProcessors()
            return (cpus / 2).coerceIn(2, 4)
        }

        fun fromBytes(
            modelBytes: ByteArray,
            intraOpThreads: Int = defaultThreadCount()
        ): OnnxDocumentModel {
            val env = OrtEnvironment.getEnvironment()
            val session = OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(intraOpThreads.coerceIn(1, 8))
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                env.createSession(modelBytes, opts)
            }
            return OnnxDocumentModel(env, session)
        }

        fun fromFile(
            modelFile: File,
            intraOpThreads: Int = defaultThreadCount()
        ): OnnxDocumentModel {
            require(modelFile.exists() && modelFile.isFile) {
                "ONNX model file not found: ${modelFile.absolutePath}"
            }
            val env = OrtEnvironment.getEnvironment()
            val session = OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(intraOpThreads.coerceIn(1, 8))
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                env.createSession(modelFile.absolutePath, opts)
            }
            return OnnxDocumentModel(env, session)
        }

        /**
         * Converts ARGB_8888 pixels to DocAligner NCHW Float32 tensor in BGR order normalized by / 255.0f.
         * Uses bilinear resampling when source size differs from [targetW] x [targetH].
         */
        fun preprocessArgbToBgrNchw(
            argb: IntArray,
            width: Int,
            height: Int,
            targetW: Int = INPUT_SIZE,
            targetH: Int = INPUT_SIZE
        ): FloatArray {
            val planeSize = targetW * targetH
            val out = FloatArray(3 * planeSize)
            val inv255 = 1f / 255f

            if (width == targetW && height == targetH) {
                for (i in 0 until planeSize) {
                    val c = argb[i]
                    val r = (c ushr 16) and 0xFF
                    val g = (c ushr 8) and 0xFF
                    val b = c and 0xFF
                    out[i] = b * inv255
                    out[planeSize + i] = g * inv255
                    out[2 * planeSize + i] = r * inv255
                }
                return out
            }

            val maxX = width - 1
            val maxY = height - 1
            val scaleX = width.toFloat() / targetW.toFloat()
            val scaleY = height.toFloat() / targetH.toFloat()

            for (dy in 0 until targetH) {
                val sy = ((dy + 0.5f) * scaleY - 0.5f).coerceIn(0f, maxY.toFloat())
                val y0 = floor(sy).toInt().coerceIn(0, maxY)
                val y1 = min(y0 + 1, maxY)
                val fy = sy - y0
                val row0 = y0 * width
                val row1 = y1 * width
                val dstRow = dy * targetW

                for (dx in 0 until targetW) {
                    val sx = ((dx + 0.5f) * scaleX - 0.5f).coerceIn(0f, maxX.toFloat())
                    val x0 = floor(sx).toInt().coerceIn(0, maxX)
                    val x1 = min(x0 + 1, maxX)
                    val fx = sx - x0

                    val c00 = argb[row0 + x0]
                    val c10 = argb[row0 + x1]
                    val c01 = argb[row1 + x0]
                    val c11 = argb[row1 + x1]

                    val w00 = (1f - fx) * (1f - fy)
                    val w10 = fx * (1f - fy)
                    val w01 = (1f - fx) * fy
                    val w11 = fx * fy

                    val r = ((c00 ushr 16) and 0xFF) * w00 +
                        ((c10 ushr 16) and 0xFF) * w10 +
                        ((c01 ushr 16) and 0xFF) * w01 +
                        ((c11 ushr 16) and 0xFF) * w11
                    val g = ((c00 ushr 8) and 0xFF) * w00 +
                        ((c10 ushr 8) and 0xFF) * w10 +
                        ((c01 ushr 8) and 0xFF) * w01 +
                        ((c11 ushr 8) and 0xFF) * w11
                    val b = (c00 and 0xFF) * w00 +
                        (c10 and 0xFF) * w10 +
                        (c01 and 0xFF) * w01 +
                        (c11 and 0xFF) * w11

                    val dstIdx = dstRow + dx
                    out[dstIdx] = b * inv255
                    out[planeSize + dstIdx] = g * inv255
                    out[2 * planeSize + dstIdx] = r * inv255
                }
            }
            return out
        }

        /**
         * Decodes a flattened `[1, 4, hmH, hmW]` probability heatmap into a canonical clockwise [DocumentQuad]
         * using per-channel adaptive thresholding, 4-connected dominant component extraction (weighted by
         * probability mass), sub-pixel centroid estimation, and strict geometric validation.
         */
        fun decodeHeatmapToQuad(
            heatmap: FloatArray,
            channels: Int,
            hmH: Int,
            hmW: Int,
            threshold: Float = DEFAULT_HEATMAP_THRESHOLD,
            minCornerPeak: Float = DEFAULT_MIN_CORNER_PEAK
        ): HeatmapDecodeResult {
            val confs = FloatArray(4)
            if (channels < 4 || hmH <= 0 || hmW <= 0) {
                return HeatmapDecodeResult(null, confs, 0f, 0f, "INVALID_HEATMAP_DIM")
            }
            val planeSize = hmH * hmW
            if (heatmap.size < 4 * planeSize) {
                return HeatmapDecodeResult(null, confs, 0f, 0f, "HEATMAP_SIZE_MISMATCH")
            }

            val visited = BooleanArray(planeSize)
            val queue = IntArray(planeSize)
            val points = ArrayList<NormalizedPoint>(4)

            for (ch in 0 until 4) {
                val offset = ch * planeSize
                var peakVal = 0f
                for (i in 0 until planeSize) {
                    val v = heatmap[offset + i]
                    if (v > peakVal) peakVal = v
                }
                confs[ch] = peakVal

                val effectiveMinPeak = max(minCornerPeak, threshold)
                if (peakVal < effectiveMinPeak) {
                    return HeatmapDecodeResult(
                        quad = null,
                        cornerConfidences = confs,
                        minConfidence = confs.minOrNull() ?: 0f,
                        meanConfidence = confs.average().toFloat(),
                        rejectReason = "LOW_CONFIDENCE_CH_$ch(${"%.2f".format(peakVal)})"
                    )
                }

                val activeThresh = max(threshold, peakVal * 0.35f)
                visited.fill(false)

                var bestMass = -1.0
                var bestPeak = -1f
                var bestWeightedX = 0.0
                var bestWeightedY = 0.0
                var bestCount = 0

                for (start in 0 until planeSize) {
                    if (visited[start] || heatmap[offset + start] < activeThresh) continue

                    var head = 0
                    var tail = 0
                    visited[start] = true
                    queue[tail++] = start

                    var mass = 0.0
                    var compPeak = 0f
                    var sumX = 0.0
                    var sumY = 0.0
                    var count = 0

                    while (head < tail) {
                        val idx = queue[head++]
                        val x = idx % hmW
                        val y = idx / hmW
                        val v = heatmap[offset + idx]
                        val wVal = v.toDouble()
                        mass += wVal
                        sumX += x * wVal
                        sumY += y * wVal
                        if (v > compPeak) compPeak = v
                        count++

                        if (x > 0) {
                            val ni = idx - 1
                            if (!visited[ni] && heatmap[offset + ni] >= activeThresh) {
                                visited[ni] = true
                                queue[tail++] = ni
                            }
                        }
                        if (x < hmW - 1) {
                            val ni = idx + 1
                            if (!visited[ni] && heatmap[offset + ni] >= activeThresh) {
                                visited[ni] = true
                                queue[tail++] = ni
                            }
                        }
                        if (y > 0) {
                            val ni = idx - hmW
                            if (!visited[ni] && heatmap[offset + ni] >= activeThresh) {
                                visited[ni] = true
                                queue[tail++] = ni
                            }
                        }
                        if (y < hmH - 1) {
                            val ni = idx + hmW
                            if (!visited[ni] && heatmap[offset + ni] >= activeThresh) {
                                visited[ni] = true
                                queue[tail++] = ni
                            }
                        }
                    }

                    // Prefer highest probability mass; tie-break by peak probability (min area >= 1 pixel)
                    if (count >= 1 && (mass > bestMass || (mass == bestMass && compPeak > bestPeak))) {
                        bestMass = mass
                        bestPeak = compPeak
                        bestWeightedX = sumX
                        bestWeightedY = sumY
                        bestCount = count
                    }
                }

                if (bestCount < 1 || bestMass <= 1e-6) {
                    return HeatmapDecodeResult(
                        quad = null,
                        cornerConfidences = confs,
                        minConfidence = confs.minOrNull() ?: 0f,
                        meanConfidence = confs.average().toFloat(),
                        rejectReason = "NO_COMPONENT_CH_$ch"
                    )
                }

                val cx = ((bestWeightedX / bestMass) + 0.5) / hmW.toDouble()
                val cy = ((bestWeightedY / bestMass) + 0.5) / hmH.toDouble()
                points.add(NormalizedPoint(cx.toFloat(), cy.toFloat()).clamped())
            }

            val ordered = DocumentRectifier.orderPointsClockwise(points)
            val minConf = confs.minOrNull() ?: 0f
            val meanConf = confs.average().toFloat()

            if (!isValidDetectedQuad(ordered)) {
                return HeatmapDecodeResult(
                    quad = null,
                    cornerConfidences = confs,
                    minConfidence = minConf,
                    meanConfidence = meanConf,
                    rejectReason = "GEOMETRY_REJECTED"
                )
            }

            return HeatmapDecodeResult(
                quad = ordered,
                cornerConfidences = confs,
                minConfidence = minConf,
                meanConfidence = meanConf,
                rejectReason = null
            )
        }

        /**
         * Geometric sanity gate for decoded document quads (convexity, area, edge lengths, angles, opposite ratio).
         */
        fun isValidDetectedQuad(quad: DocumentQuad): Boolean {
            if (!quad.isConvex()) return false
            val area = quad.area()
            if (area < 0.06f || area > 0.999f) return false

            val pts = quad.asList()
            val sides = FloatArray(4)
            for (i in 0 until 4) {
                val a = pts[i]
                val b = pts[(i + 1) % 4]
                sides[i] = hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()).toFloat()
                if (sides[i] < 0.12f) return false
            }

            val horizRatio = min(sides[0], sides[2]) / max(sides[0], sides[2])
            val vertRatio = min(sides[1], sides[3]) / max(sides[1], sides[3])
            if (horizRatio < 0.30f || vertRatio < 0.30f) return false

            for (i in 0 until 4) {
                val prev = pts[(i + 3) % 4]
                val curr = pts[i]
                val next = pts[(i + 1) % 4]
                val v1x = prev.x - curr.x
                val v1y = prev.y - curr.y
                val v2x = next.x - curr.x
                val v2y = next.y - curr.y
                val denom = hypot(v1x.toDouble(), v1y.toDouble()) * hypot(v2x.toDouble(), v2y.toDouble())
                if (denom < 1e-5) return false
                val cosA = ((v1x * v2x + v1y * v2y) / denom).coerceIn(-1.0, 1.0)
                val angleDeg = acos(cosA) * 180.0 / PI
                if (angleDeg < 35.0 || angleDeg > 145.0) return false
            }
            return true
        }

        /**
         * Checks whether the outer 2px border ring has noticeably darker background pixels than the center paper.
         */
        internal fun hasVisibleOuterBorder(argb: IntArray, w: Int, h: Int): Boolean {
            if (w < 16 || h < 16) return false
            val x0 = (w * 0.25f).roundToInt()
            val x1 = (w * 0.75f).roundToInt()
            val y0 = (h * 0.25f).roundToInt()
            val y1 = (h * 0.75f).roundToInt()
            val centerHist = IntArray(256)
            var centerCnt = 0
            for (y in y0 until y1 step 2) {
                val row = y * w
                for (x in x0 until x1 step 2) {
                    val lum = lumaOf(argb[row + x]).roundToInt().coerceIn(0, 255)
                    centerHist[lum]++
                    centerCnt++
                }
            }
            if (centerCnt == 0) return false
            val target = (centerCnt * 0.80f).roundToInt().coerceIn(1, centerCnt)
            var acc = 0
            var paperP80 = 200
            for (b in 0..255) {
                acc += centerHist[b]
                if (acc >= target) {
                    paperP80 = b
                    break
                }
            }
            val darkThresh = (paperP80 - 30).coerceAtLeast(40)
            var borderCnt = 0
            var darkCnt = 0
            for (y in 0 until h) {
                val row = y * w
                if (y <= 1 || y >= h - 2) {
                    for (x in 0 until w) {
                        borderCnt++
                        if (lumaOf(argb[row + x]) < darkThresh) darkCnt++
                    }
                } else {
                    for (x in intArrayOf(0, 1, w - 2, w - 1)) {
                        borderCnt++
                        if (lumaOf(argb[row + x]) < darkThresh) darkCnt++
                    }
                }
            }
            return borderCnt > 0 && (darkCnt.toFloat() / borderCnt) >= 0.08f
        }

        /**
         * Refines a detected quad if any predicted edge snapped onto an interior printed frame line
         * (e.g. certificate border or table box) while identical bright paper clearly continues outside.
         * Walks only those affected edges outward until hitting the actual desk/background drop-off
         * or image boundary. Strictly matches interior paper RGB + luma so light wooden desks are never
         * falsely expanded.
         */
        internal fun refineQuadAgainstInteriorPrintedLines(
            quad: DocumentQuad,
            argb: IntArray,
            w: Int,
            h: Int
        ): DocumentQuad {
            if (w < 32 || h < 32 || argb.size < w * h) return quad
            val ordered = DocumentRectifier.orderQuadClockwise(quad)

            // 1. Model bright interior paper appearance (P70..P95 brightness ignores ink/stamps)
            val interiorSamples = ArrayList<Int>(81)
            for (iy in 0 until 9) {
                val v = 0.15f + 0.70f * (iy / 8f)
                for (ix in 0 until 9) {
                    val u = 0.15f + 0.70f * (ix / 8f)
                    val topX = ordered.topLeft.x * (1f - u) + ordered.topRight.x * u
                    val topY = ordered.topLeft.y * (1f - u) + ordered.topRight.y * u
                    val botX = ordered.bottomLeft.x * (1f - u) + ordered.bottomRight.x * u
                    val botY = ordered.bottomLeft.y * (1f - u) + ordered.bottomRight.y * u
                    val px = ((topX * (1f - v) + botX * v) * w).roundToInt().coerceIn(0, w - 1)
                    val py = ((topY * (1f - v) + botY * v) * h).roundToInt().coerceIn(0, h - 1)
                    interiorSamples.add(argb[py * w + px])
                }
            }
            if (interiorSamples.size < 20) return ordered
            interiorSamples.sortBy { lumaOf(it) }
            val startIdx = (interiorSamples.size * 0.65f).roundToInt().coerceIn(0, interiorSamples.lastIndex)
            val endIdx = (interiorSamples.size * 0.95f).roundToInt().coerceIn(startIdx + 1, interiorSamples.size)
            var sumR = 0f
            var sumG = 0f
            var sumB = 0f
            var sumL = 0f
            val cnt = endIdx - startIdx
            for (i in startIdx until endIdx) {
                val c = interiorSamples[i]
                val r = ((c ushr 16) and 0xFF).toFloat()
                val g = ((c ushr 8) and 0xFF).toFloat()
                val b = (c and 0xFF).toFloat()
                sumR += r
                sumG += g
                sumB += b
                sumL += 0.299f * r + 0.587f * g + 0.114f * b
            }
            val paperR = sumR / cnt
            val paperG = sumG / cnt
            val paperB = sumB / cnt
            val paperLuma = sumL / cnt
            if (paperLuma < 110f) return ordered

            fun isSamePaper(c: Int): Boolean {
                val r = ((c ushr 16) and 0xFF).toFloat()
                val g = ((c ushr 8) and 0xFF).toFloat()
                val b = (c and 0xFF).toFloat()
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val colorDist = abs(r - paperR) + abs(g - paperG) + abs(b - paperB)
                return colorDist <= 42f && abs(luma - paperLuma) <= 24f
            }

            val pts = arrayOf(
                ordered.topLeft.x * w to ordered.topLeft.y * h,
                ordered.topRight.x * w to ordered.topRight.y * h,
                ordered.bottomRight.x * w to ordered.bottomRight.y * h,
                ordered.bottomLeft.x * w to ordered.bottomLeft.y * h
            )
            val cx = (pts[0].first + pts[1].first + pts[2].first + pts[3].first) * 0.25f
            val cy = (pts[0].second + pts[1].second + pts[2].second + pts[3].second) * 0.25f

            val outNx = FloatArray(4)
            val outNy = FloatArray(4)
            val lineOff = FloatArray(4)
            val shifts = FloatArray(4)
            var anyShifted = false

            val maxShiftPx = max(w, h) * 0.14f
            val stepPx = max(1.5f, min(w, h) / 140f)
            val probeStartPx = max(2.5f, min(w, h) / 90f)
            val probeEndPx = max(6.0f, min(w, h) / 36f)
            val samplesPerSide = 24

            for (s in 0 until 4) {
                val a = pts[s]
                val b = pts[(s + 1) % 4]
                val dx = b.first - a.first
                val dy = b.second - a.second
                val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                if (len < 12f) return ordered

                // Outward unit normal pointing AWAY from quad centroid
                var nx = -dy / len
                var ny = dx / len
                val midX = (a.first + b.first) * 0.5f
                val midY = (a.second + b.second) * 0.5f
                if (nx * (midX - cx) + ny * (midY - cy) < 0f) {
                    nx = -nx
                    ny = -ny
                }
                outNx[s] = nx
                outNy[s] = ny
                lineOff[s] = nx * a.first + ny * a.second

                // Skip edges already flush with image frame
                val flushMargin = 1.6f
                val alreadyFlush = (a.first <= flushMargin && b.first <= flushMargin) ||
                    (a.first >= w - 1 - flushMargin && b.first >= w - 1 - flushMargin) ||
                    (a.second <= flushMargin && b.second <= flushMargin) ||
                    (a.second >= h - 1 - flushMargin && b.second >= h - 1 - flushMargin)
                if (alreadyFlush) continue

                // Check exterior band just outside the predicted edge (past any 1-2px printed border line)
                var extChecks = 0
                var extPaper = 0
                val probeDists = floatArrayOf(probeStartPx, (probeStartPx + probeEndPx) * 0.5f, probeEndPx)
                for (d in probeDists) {
                    for (k in 0 until samplesPerSide) {
                        val t = 0.12f + 0.76f * (k.toFloat() / (samplesPerSide - 1))
                        val ex = (a.first + dx * t + nx * d).roundToInt()
                        val ey = (a.second + dy * t + ny * d).roundToInt()
                        if (ex in 0 until w && ey in 0 until h) {
                            extChecks++
                            if (isSamePaper(argb[ey * w + ex])) extPaper++
                        }
                    }
                }
                if (extChecks < 12) continue
                val extPaperRatio = extPaper.toFloat() / extChecks
                if (extPaperRatio < 0.65f) continue

                // White paper continues past this edge: walk outward until background drop-off or frame edge
                var bestShift = probeStartPx
                var d = probeStartPx
                while (d <= maxShiftPx) {
                    var inBounds = 0
                    var paperHits = 0
                    for (k in 0 until samplesPerSide) {
                        val t = 0.12f + 0.76f * (k.toFloat() / (samplesPerSide - 1))
                        val ex = (a.first + dx * t + nx * d).roundToInt()
                        val ey = (a.second + dy * t + ny * d).roundToInt()
                        if (ex in 0 until w && ey in 0 until h) {
                            inBounds++
                            if (isSamePaper(argb[ey * w + ex])) paperHits++
                        }
                    }
                    if (inBounds < 6) {
                        // Paper continued all the way to the image boundary
                        bestShift = d
                        break
                    }
                    val ratio = paperHits.toFloat() / inBounds
                    if (ratio >= 0.48f) {
                        bestShift = d
                        d += stepPx
                    } else {
                        break
                    }
                }

                if (bestShift >= probeStartPx) {
                    shifts[s] = bestShift
                    lineOff[s] += bestShift
                    anyShifted = true
                }
            }

            if (!anyShifted) return ordered

            // Recompute 4 corners from the intersections of the 4 (possibly outward-shifted) lines
            val newPts = ArrayList<NormalizedPoint>(4)
            for (i in 0 until 4) {
                val s1 = (i + 3) % 4
                val s2 = i
                val a1 = outNx[s1].toDouble()
                val b1 = outNy[s1].toDouble()
                val c1 = lineOff[s1].toDouble()
                val a2 = outNx[s2].toDouble()
                val b2 = outNy[s2].toDouble()
                val c2 = lineOff[s2].toDouble()
                val det = a1 * b2 - a2 * b1
                if (abs(det) < 1e-4) return ordered
                val ix = ((c1 * b2 - c2 * b1) / det).toFloat() / w.toFloat()
                val iy = ((a1 * c2 - a2 * c1) / det).toFloat() / h.toFloat()
                newPts.add(NormalizedPoint(ix, iy).clamped())
            }

            val refined = DocumentRectifier.orderPointsClockwise(newPts)
            return if (isValidDetectedQuad(refined)) refined else ordered
        }

        internal fun sampleDarkBorderColorArgb(argb: IntArray, w: Int, h: Int): Pair<Boolean, Int> {
            if (w < 16 || h < 16 || argb.size < w * h) return false to 0xFF000000.toInt()
            if (!hasVisibleOuterBorder(argb, w, h)) return false to 0xFF000000.toInt()

            val pad = (min(w, h) / 20).coerceIn(1, 3)
            val borderPixels = ArrayList<Int>(2 * pad * (w + h))
            for (y in 0 until h) {
                val row = y * w
                if (y < pad || y >= h - pad) {
                    for (x in 0 until w) borderPixels.add(argb[row + x])
                } else {
                    for (x in 0 until pad) borderPixels.add(argb[row + x])
                    for (x in (w - pad) until w) borderPixels.add(argb[row + x])
                }
            }
            if (borderPixels.isEmpty()) return false to 0xFF000000.toInt()
            borderPixels.sortBy { lumaOf(it) }
            val takeCnt = (borderPixels.size * 0.35f).roundToInt().coerceIn(1, borderPixels.size)
            val rs = IntArray(takeCnt)
            val gs = IntArray(takeCnt)
            val bs = IntArray(takeCnt)
            for (i in 0 until takeCnt) {
                val c = borderPixels[i]
                rs[i] = (c ushr 16) and 0xFF
                gs[i] = (c ushr 8) and 0xFF
                bs[i] = c and 0xFF
            }
            rs.sort(); gs.sort(); bs.sort()
            val mid = takeCnt / 2
            val medColor = (0xFF shl 24) or (rs[mid] shl 16) or (gs[mid] shl 8) or bs[mid]
            return true to medColor
        }

        internal data class PaddedArgbBuffer(
            val argb: IntArray,
            val padW: Int,
            val padH: Int,
            val padX: Int,
            val padY: Int
        )

        internal fun padArgbWithBorder(
            argb: IntArray,
            w: Int,
            h: Int,
            padRatio: Float,
            fillColor: Int
        ): PaddedArgbBuffer {
            val padX = (w * padRatio).roundToInt().coerceAtLeast(4)
            val padY = (h * padRatio).roundToInt().coerceAtLeast(4)
            val padW = w + 2 * padX
            val padH = h + 2 * padY
            val out = IntArray(padW * padH) { fillColor }
            for (y in 0 until h) {
                System.arraycopy(argb, y * w, out, (y + padY) * padW + padX, w)
            }
            return PaddedArgbBuffer(out, padW, padH, padX, padY)
        }

        private fun lumaOf(c: Int): Float {
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            return 0.299f * r + 0.587f * g + 0.114f * b
        }
    }
}

/**
 * Application-level thread-safe lazy cache for Android asset-backed [OnnxDocumentModel].
 */
object OnnxDocumentDetector {

    private val initLock = Any()

    @Volatile
    private var cachedModel: OnnxDocumentModel? = null

    @Volatile
    private var loadAttempted = false

    @Volatile
    private var lastLoadError: String? = null

    private fun getOrCreateModel(context: Context): OnnxDocumentModel? {
        cachedModel?.let { return it }
        if (loadAttempted) return null
        synchronized(initLock) {
            cachedModel?.let { return it }
            if (loadAttempted) return null
            loadAttempted = true
            return try {
                val appContext = context.applicationContext
                val modelBytes = appContext.assets.open(OnnxDocumentModel.MODEL_ASSET_PATH).use { it.readBytes() }
                OnnxDocumentModel.fromBytes(modelBytes).also {
                    cachedModel = it
                    lastLoadError = null
                }
            } catch (t: Throwable) {
                lastLoadError = "${t.javaClass.simpleName}: ${t.message}"
                null
            }
        }
    }

    internal fun getModelOrNull(context: Context): Pair<OnnxDocumentModel?, String?> {
        val model = getOrCreateModel(context)
        return model to lastLoadError
    }

    /**
     * Runs Tier-1 ONNX inference on an Android [Bitmap]. Safely returns NONE on load/runtime error.
     */
    fun detect(context: Context, bitmap: Bitmap): DocumentDetectionResult {
        if (bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) {
            return DocumentDetectionResult(null, DetectionEngine.NONE, detail = "Invalid bitmap")
        }
        val model = getOrCreateModel(context)
            ?: return DocumentDetectionResult(
                quad = null,
                engine = DetectionEngine.NONE,
                detail = lastLoadError ?: "ONNX model unavailable"
            )

        val maxDim = 384
        val scale = min(1f, maxDim.toFloat() / max(bitmap.width, bitmap.height).toFloat())
        val targetW = max(16, (bitmap.width * scale).roundToInt())
        val targetH = max(16, (bitmap.height * scale).roundToInt())
        val scaled = if (targetW < bitmap.width || targetH < bitmap.height) {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        } else {
            bitmap
        }
        return try {
            val pixels = IntArray(scaled.width * scaled.height)
            scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
            model.detectFromArgb(pixels, scaled.width, scaled.height)
        } catch (t: Throwable) {
            DocumentDetectionResult(
                quad = null,
                engine = DetectionEngine.NONE,
                detail = "ONNX runtime error: ${t.javaClass.simpleName}: ${t.message}"
            )
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    fun release() {
        synchronized(initLock) {
            cachedModel?.close()
            cachedModel = null
            loadAttempted = false
            lastLoadError = null
        }
    }
}

/**
 * Hybrid Cascade Document Boundary Detector:
 * - Tier 1: DocAligner LCNet100 ONNX model (with dark-border virtual padding for tight-framed sheets)
 * - Cross-arbitration: Anti-leak dark-mat foreground paper mask IoU guard against interior printed frames
 * - Tier 2: Pure-Kotlin DocumentRectifier traditional CV engine (guaranteed offline fallback)
 */
object HybridDocumentDetector {

    /**
     * Android entry point for camera captures, doc-camera shots, and DocumentCropScreen.
     * Scales preserving aspect ratio to ~384px once and runs the unified JVM-testable hybrid pipeline.
     */
    fun detectDocumentQuad(context: Context, bitmap: Bitmap): DocumentDetectionResult {
        if (bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) {
            return DocumentDetectionResult(null, DetectionEngine.NONE, detail = "Invalid bitmap")
        }
        val (model, loadErr) = OnnxDocumentDetector.getModelOrNull(context)
        val maxDim = 384
        val scale = min(1f, maxDim.toFloat() / max(bitmap.width, bitmap.height).toFloat())
        val targetW = max(16, (bitmap.width * scale).roundToInt())
        val targetH = max(16, (bitmap.height * scale).roundToInt())
        val scaled = if (targetW < bitmap.width || targetH < bitmap.height) {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        } else {
            bitmap
        }
        return try {
            val pixels = IntArray(scaled.width * scaled.height)
            scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
            val res = detectFromArgb(model, pixels, scaled.width, scaled.height)
            if (model == null && res.quad == null && !loadErr.isNullOrBlank()) {
                res.copy(detail = "${res.detail} ($loadErr)")
            } else {
                res
            }
        } catch (t: Throwable) {
            DocumentDetectionResult(
                quad = null,
                engine = DetectionEngine.NONE,
                detail = "Hybrid detector error: ${t.javaClass.simpleName}: ${t.message}"
            )
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    /**
     * Pure-JVM testable entry point for full Hybrid Cascade verification.
     */
    fun detectFromArgb(
        model: OnnxDocumentModel?,
        argb: IntArray,
        width: Int,
        height: Int
    ): DocumentDetectionResult {
        val cvStartNs = System.nanoTime()
        val darkMat = runCatching {
            DocumentRectifier.detectDarkMatPaperMask(argb, width, height)
        }.getOrElse {
            DocumentRectifier.DarkMatPaperMaskResult(null, 0f, false, false, null, 0, 0)
        }
        val darkMatMs = ((System.nanoTime() - cvStartNs) / 1_000_000L).coerceAtLeast(0L)

        val onnxCandidates = if (model != null) {
            runCatching {
                model.detectCandidatesFromArgb(argb, width, height, tryPadded = darkMat.hasDarkBorder)
            }.getOrElse { t ->
                listOf(
                    DocumentDetectionResult(
                        quad = null,
                        engine = DetectionEngine.NONE,
                        detail = "ONNX exception: ${t.javaClass.simpleName}: ${t.message}"
                    )
                )
            }
        } else {
            listOf(DocumentDetectionResult(null, DetectionEngine.NONE, detail = "Model is null"))
        }
        val validOnnx = onnxCandidates.filter { it.quad != null }
        val onnxMsTotal = onnxCandidates.sumOf { it.inferenceMs }

        // Hybrid cross-arbitration on clean dark-mat scans:
        // Compare raw ONNX, margin-guarded ONNX, padded ONNX, and anti-leak CV by exact spatial IoU
        // against the physical paper silhouette so interior certificate borders can never hijack corners.
        if (darkMat.isDarkMat && darkMat.quad != null && darkMat.fgMask != null && darkMat.fitScore >= 0.94f) {
            var bestOnnx: DocumentDetectionResult? = null
            var bestOnnxIoU = -1f
            for (cand in validOnnx) {
                val q = cand.quad ?: continue
                val iou = DocumentRectifier.quadIoUWithMask(q, darkMat.fgMask, darkMat.maskW, darkMat.maskH)
                if (iou > bestOnnxIoU + 0.008f ||
                    (abs(iou - bestOnnxIoU) <= 0.008f && bestOnnx != null && cand.confidence > bestOnnx.confidence)
                ) {
                    bestOnnx = cand
                    bestOnnxIoU = iou
                }
            }

            if (bestOnnx != null && bestOnnxIoU >= darkMat.fitScore - 0.018f) {
                return bestOnnx.copy(
                    inferenceMs = onnxMsTotal + darkMatMs,
                    detail = "${bestOnnx.detail} [IoU=${"%.2f".format(bestOnnxIoU)}]"
                )
            }
            return DocumentDetectionResult(
                quad = darkMat.quad,
                engine = DetectionEngine.ENGINE_CV_FALLBACK,
                confidence = min(0.95f, darkMat.fitScore),
                inferenceMs = onnxMsTotal + darkMatMs,
                detail = "Hybrid CV dark-mat guard (IoU=${"%.2f".format(darkMat.fitScore)})"
            )
        }

        // Non-dark-mat / wood / cluttered desk: prefer ONNX (padded if clearly recovering outer sheet, else margin-guarded/raw)
        if (validOnnx.isNotEmpty()) {
            val raw = onnxCandidates.firstOrNull()
            val padded = validOnnx.lastOrNull { it.detail.startsWith("ONNX+Pad") }
            val guarded = validOnnx.firstOrNull { it.detail.contains("margin-guarded") }
            if (padded != null && padded.quad != null) {
                val rawQ = raw?.quad
                if (rawQ == null ||
                    ((padded.quad.area() - rawQ.area()) >= 0.08f && padded.confidence >= (raw.confidence - 0.05f))
                ) {
                    return padded.copy(inferenceMs = onnxMsTotal)
                }
            }
            return (guarded ?: validOnnx.first()).copy(inferenceMs = onnxMsTotal)
        }

        // Tier 2: Full CV fallback
        val fallbackStartNs = System.nanoTime()
        val cvQuad = darkMat.quad ?: runCatching {
            DocumentRectifier.detectDocumentQuadFromArgb(argb, width, height)
        }.getOrNull()
        val cvMs = darkMatMs + ((System.nanoTime() - fallbackStartNs) / 1_000_000L).coerceAtLeast(0L)
        val onnxErr = onnxCandidates.firstOrNull()?.detail ?: "ONNX returned null"

        return if (cvQuad != null) {
            DocumentDetectionResult(
                quad = cvQuad,
                engine = DetectionEngine.ENGINE_CV_FALLBACK,
                confidence = max(0.55f, min(0.92f, darkMat.fitScore)),
                inferenceMs = cvMs,
                detail = "CV fallback after ONNX ($onnxErr)"
            )
        } else {
            DocumentDetectionResult(
                quad = null,
                engine = DetectionEngine.NONE,
                inferenceMs = onnxMsTotal + cvMs,
                detail = "Both ONNX ($onnxErr) and CV returned null"
            )
        }
    }
}
