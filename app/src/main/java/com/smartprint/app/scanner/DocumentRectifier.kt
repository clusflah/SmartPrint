package com.smartprint.app.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import com.smartprint.app.model.DocumentQuad
import com.smartprint.app.model.NormalizedPoint
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 100% offline, zero-GMS, pure-Kotlin document boundary detector and perspective rectifier.
 *
 * Detection pipeline:
 * 1. Downscale to ~300px working resolution (area-averaged).
 * 2. Model center paper appearance (P75..P90 bright low-chroma pixels) & outer-border background.
 * 3. Multi-strategy candidate generation:
 *    - Strategy 0 (Primary): Border-seeded background flood-fill -> complement hull -> 4-corner quad
 *      (immune to interior text, red header rules, tables, and supports 90%..99% high-coverage sheets).
 *    - Strategy A: Heavy morphological closing (erases thick headers/text) -> oriented Hough quad.
 *    - Strategy B: Multi-threshold paper-likeness segmentation -> convex hull quad.
 * 4. Unified multi-cue scorer with signed outward-to-inward polarity, Outside-is-Paper rejection,
 *    and high-coverage edge-hugging support.
 */
object DocumentRectifier {

    private const val WORK_MAX_DIM = 300
    private const val MASK_MAX_DIM = 220
    private const val ANGLE_BINS = 180

    private val COS_LUT = DoubleArray(ANGLE_BINS) { cos(it * PI / 180.0) }
    private val SIN_LUT = DoubleArray(ANGLE_BINS) { sin(it * PI / 180.0) }

    /**
     * Result of anti-leak dark-mat border flood-fill segmentation, returning both the best
     * outer-paper quad and its foreground mask for hybrid ONNX/CV spatial IoU arbitration.
     */
    data class DarkMatPaperMaskResult(
        val quad: DocumentQuad?,
        val fitScore: Float,
        val isDarkMat: Boolean,
        val hasDarkBorder: Boolean,
        val fgMask: BooleanArray?,
        val maskW: Int,
        val maskH: Int
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DarkMatPaperMaskResult) return false
            return quad == other.quad &&
                fitScore == other.fitScore &&
                isDarkMat == other.isDarkMat &&
                hasDarkBorder == other.hasDarkBorder &&
                (fgMask?.contentEquals(other.fgMask) ?: (other.fgMask == null)) &&
                maskW == other.maskW &&
                maskH == other.maskH
        }

        override fun hashCode(): Int {
            var result = quad?.hashCode() ?: 0
            result = 31 * result + fitScore.hashCode()
            result = 31 * result + isDarkMat.hashCode()
            result = 31 * result + hasDarkBorder.hashCode()
            result = 31 * result + (fgMask?.contentHashCode() ?: 0)
            result = 31 * result + maskW
            result = 31 * result + maskH
            return result
        }
    }

    /**
     * Pure-Kotlin spatial IoU between a convex clockwise [DocumentQuad] and a [maskW]x[maskH]
     * foreground paper mask. Evaluates 4 half-plane inequalities per pixel (<0.5ms on 220px grid).
     */
    fun quadIoUWithMask(quad: DocumentQuad, fgMask: BooleanArray, maskW: Int, maskH: Int): Float {
        if (maskW <= 0 || maskH <= 0 || fgMask.size < maskW * maskH || !quad.isConvex()) return 0f
        val ordered = orderQuadClockwise(quad)
        val x0 = ordered.topLeft.x * maskW; val y0 = ordered.topLeft.y * maskH
        val x1 = ordered.topRight.x * maskW; val y1 = ordered.topRight.y * maskH
        val x2 = ordered.bottomRight.x * maskW; val y2 = ordered.bottomRight.y * maskH
        val x3 = ordered.bottomLeft.x * maskW; val y3 = ordered.bottomLeft.y * maskH

        val dx0 = x1 - x0; val dy0 = y1 - y0
        val dx1 = x2 - x1; val dy1 = y2 - y1
        val dx2 = x3 - x2; val dy2 = y3 - y2
        val dx3 = x0 - x3; val dy3 = y0 - y3

        var inter = 0
        var union = 0
        for (y in 0 until maskH) {
            val py = y + 0.5f
            val row = y * maskW
            val t0y = dx0 * (py - y0)
            val t1y = dx1 * (py - y1)
            val t2y = dx2 * (py - y2)
            val t3y = dx3 * (py - y3)
            for (x in 0 until maskW) {
                val px = x + 0.5f
                val inside = (t0y - dy0 * (px - x0) >= 0f) &&
                    (t1y - dy1 * (px - x1) >= 0f) &&
                    (t2y - dy2 * (px - x2) >= 0f) &&
                    (t3y - dy3 * (px - x3) >= 0f)
                val fg = fgMask[row + x]
                if (inside && fg) {
                    inter++
                    union++
                } else if (inside || fg) {
                    union++
                }
            }
        }
        return if (union > 0) inter.toFloat() / union.toFloat() else 0f
    }

    /**
     * Fast anti-leak dark-mat paper mask & outer-quad detector (JVM-testable).
     * Uses red/blue-stamp-immune brightness `max(lum, 0.85 * max(R,G,B))` on dark scan mats and
     * 3x3 morphological erosion before border BFS so interior double printed borders & edge stamps
     * can never form a leak bridge into the document interior.
     */
    fun detectDarkMatPaperMask(argb: IntArray, width: Int, height: Int): DarkMatPaperMaskResult {
        val empty = DarkMatPaperMaskResult(null, 0f, false, false, null, 0, 0)
        if (width < 32 || height < 32 || argb.size < width * height) return empty

        val (w, h, workArgb) = if (max(width, height) > MASK_MAX_DIM) {
            downscaleArea(argb, width, height, MASK_MAX_DIM)
        } else {
            Triple(width, height, argb)
        }
        val n = w * h

        val r = FloatArray(n)
        val g = FloatArray(n)
        val b = FloatArray(n)
        val luma = FloatArray(n)
        val rawPaperScore = FloatArray(n)
        val brightScore = FloatArray(n)
        for (i in 0 until n) {
            val c = workArgb[i]
            val rv = ((c ushr 16) and 0xFF).toFloat()
            val gv = ((c ushr 8) and 0xFF).toFloat()
            val bv = (c and 0xFF).toFloat()
            r[i] = rv
            g[i] = gv
            b[i] = bv
            val lum = 0.299f * rv + 0.587f * gv + 0.114f * bv
            luma[i] = lum
            val maxC = max(rv, max(gv, bv))
            val minC = min(rv, min(gv, bv))
            rawPaperScore[i] = lum - 0.35f * (maxC - minC)
            brightScore[i] = max(lum, 0.85f * maxC)
        }

        val model = estimatePaperAndBorderModel(r, g, b, luma, rawPaperScore, brightScore, w, h)
        val isDarkMat = model.isDarkMat
        val scoreArr = if (isDarkMat) brightScore else rawPaperScore
        val bgRef = if (isDarkMat) model.borderBrightBgScore else model.borderBgScore
        val paperRef = if (isDarkMat) model.paperBrightP80 else model.paperScoreP80
        val gap = paperRef - bgRef
        if (gap < 18f) {
            return DarkMatPaperMaskResult(null, 0f, isDarkMat, model.hasDarkBorder, null, w, h)
        }

        val ratios = if (isDarkMat) {
            floatArrayOf(0.25f, 0.35f, 0.45f)
        } else {
            floatArrayOf(0.40f, 0.55f, 0.68f)
        }
        val minDim = min(w, h).toFloat()
        val rawBg = BooleanArray(n)
        val coreBg = BooleanArray(n)
        val queue = IntArray(n)

        var bestQuad: DocumentQuad? = null
        var bestFit = 0f
        var bestMask: BooleanArray? = null

        for (ratio in ratios) {
            val thresh = bgRef + gap * ratio
            val maxColorDist = (gap * 1.4f).coerceIn(55f, 150f)

            if (isDarkMat) {
                for (i in 0 until n) {
                    rawBg[i] = scoreArr[i] < thresh
                }
            } else {
                val pCut = model.paperScoreP80 - 15f
                for (i in 0 until n) {
                    val sv = scoreArr[i]
                    rawBg[i] = if (sv < thresh) {
                        true
                    } else if (sv < pCut) {
                        val cd = abs(r[i] - model.paperR) + abs(g[i] - model.paperG) + abs(b[i] - model.paperB)
                        cd > maxColorDist
                    } else {
                        false
                    }
                }
            }

            val erodedBg = erodeBgMask3x3(rawBg, w, h)
            coreBg.fill(false)
            var head = 0
            var tail = 0

            fun trySeed(idx: Int) {
                if (erodedBg[idx] && !coreBg[idx]) {
                    coreBg[idx] = true
                    queue[tail++] = idx
                }
            }

            for (x in 0 until w) {
                trySeed(x)
                trySeed((h - 1) * w + x)
            }
            for (y in 1 until h - 1) {
                trySeed(y * w)
                trySeed(y * w + (w - 1))
            }
            if (tail == 0) continue

            while (head < tail) {
                val idx = queue[head++]
                val x = idx % w
                val y = idx / w
                if (x > 0) trySeed(idx - 1)
                if (x < w - 1) trySeed(idx + 1)
                if (y > 0) trySeed(idx - w)
                if (y < h - 1) trySeed(idx + w)
            }

            val isBg = dilateBgConstrained3x3(coreBg, rawBg, w, h)
            var bgCount = 0
            for (i in 0 until n) if (isBg[i]) bgCount++
            if (bgCount < (n * 0.005).toInt() || bgCount > (n * 0.85).toInt()) continue

            val fgAll = BooleanArray(n) { !isBg[it] }
            val comp = largestCentralComponentMaskAndHull(fgAll, w, h, maxAreaRatio = 0.995) ?: continue
            if (comp.hull.size < 4) continue
            val quadPx = simplifyConvexHullToQuad(comp.hull) ?: continue
            val q = orderPointsClockwise(
                quadPx.map { NormalizedPoint(it.first.toFloat() / w, it.second.toFloat() / h) }
            )
            if (!isGeometricallyValidQuad(q, w, h, minDim)) continue

            val fit = quadIoUWithMask(q, comp.mask, w, h)
            if (fit > bestFit) {
                bestFit = fit
                bestQuad = q
                bestMask = comp.mask
            }
        }

        if (bestQuad != null && bestQuad.isFullPage(0.008f) && !model.hasDarkBorder) {
            return DarkMatPaperMaskResult(null, 0f, isDarkMat, model.hasDarkBorder, null, w, h)
        }
        return DarkMatPaperMaskResult(
            quad = bestQuad,
            fitScore = bestFit,
            isDarkMat = isDarkMat,
            hasDarkBorder = model.hasDarkBorder,
            fgMask = bestMask,
            maskW = w,
            maskH = h
        )
    }

    /**
     * Detects the most likely document quadrilateral on an Android [Bitmap].
     * Returns normalized [0..1] corners (TL, TR, BR, BL), or null if no confident document boundary is found.
     */
    fun detectDocumentQuad(bitmap: Bitmap): DocumentQuad? {

        if (bitmap.width < 32 || bitmap.height < 32) return null
        val scale = WORK_MAX_DIM.toFloat() / max(bitmap.width, bitmap.height).toFloat()
        val targetW = max(32, (bitmap.width * scale).roundToInt()).coerceAtMost(bitmap.width)
        val targetH = max(32, (bitmap.height * scale).roundToInt()).coerceAtMost(bitmap.height)
        val scaled = if (targetW < bitmap.width || targetH < bitmap.height) {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        } else {
            bitmap
        }
        return try {
            val pixels = IntArray(scaled.width * scaled.height)
            scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
            detectDocumentQuadFromArgb(pixels, scaled.width, scaled.height)
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    /**
     * Pure-Kotlin document quad detection from ARGB pixel buffer (JVM-testable).
     */
    fun detectDocumentQuadFromArgb(argb: IntArray, width: Int, height: Int): DocumentQuad? {
        if (width < 32 || height < 32 || argb.size < width * height) return null

        val (w, h, workArgb) = if (max(width, height) > WORK_MAX_DIM) {
            downscaleArea(argb, width, height, WORK_MAX_DIM)
        } else {
            Triple(width, height, argb)
        }
        val n = w * h

        val r = FloatArray(n)
        val g = FloatArray(n)
        val b = FloatArray(n)
        val luma = FloatArray(n)
        val rawPaperScore = FloatArray(n)
        val brightScore = FloatArray(n)
        for (i in 0 until n) {
            val c = workArgb[i]
            val rv = ((c ushr 16) and 0xFF).toFloat()
            val gv = ((c ushr 8) and 0xFF).toFloat()
            val bv = (c and 0xFF).toFloat()
            r[i] = rv
            g[i] = gv
            b[i] = bv
            val lum = 0.299f * rv + 0.587f * gv + 0.114f * bv
            luma[i] = lum
            val maxC = max(rv, max(gv, bv))
            val minC = min(rv, min(gv, bv))
            val chroma = maxC - minC
            rawPaperScore[i] = lum - 0.35f * chroma
            brightScore[i] = max(lum, 0.85f * maxC)
        }

        // Model center paper appearance (robust to dark text & red header rules) and outer border background
        val model = estimatePaperAndBorderModel(r, g, b, luma, rawPaperScore, brightScore, w, h)

        // Stronger separable morphological closing to wipe out thick title strokes, red header rules & dense text
        val closeRadius = (min(w, h) * 0.03f).roundToInt().coerceIn(4, 9)
        val rClosed = morphCloseSeparable(r, w, h, closeRadius)
        val gClosed = morphCloseSeparable(g, w, h, closeRadius)
        val bClosed = morphCloseSeparable(b, w, h, closeRadius)
        val lumaClosed = morphCloseSeparable(luma, w, h, closeRadius)

        val rSmooth = boxBlur3x3(rClosed, w, h)
        val gSmooth = boxBlur3x3(gClosed, w, h)
        val bSmooth = boxBlur3x3(bClosed, w, h)
        val lumaSmooth = boxBlur3x3(lumaClosed, w, h)

        val paperScore = FloatArray(n)
        for (i in 0 until n) {
            val maxC = max(rClosed[i], max(gClosed[i], bClosed[i]))
            val minC = min(rClosed[i], min(gClosed[i], bClosed[i]))
            val chroma = maxC - minC
            paperScore[i] = lumaClosed[i] - 0.35f * chroma
        }

        val gx = FloatArray(n)
        val gy = FloatArray(n)
        val mag = FloatArray(n)
        computeCombinedSobel(rSmooth, gSmooth, bSmooth, lumaSmooth, w, h, gx, gy, mag)

        // Preserve un-closed raw channels & gradients near frame edges so thin (2..8px) dark desk strips
        // on 94%..98% high-coverage documents are never erased by large-radius morphological closing.
        val rRawSmooth = boxBlur3x3(r, w, h)
        val gRawSmooth = boxBlur3x3(g, w, h)
        val bRawSmooth = boxBlur3x3(b, w, h)
        val lumaRawSmooth = boxBlur3x3(luma, w, h)
        val rawPaperSmooth = boxBlur3x3(rawPaperScore, w, h)
        val rawGx = FloatArray(n)
        val rawGy = FloatArray(n)
        val rawMag = FloatArray(n)
        computeCombinedSobel(rRawSmooth, gRawSmooth, bRawSmooth, lumaRawSmooth, w, h, rawGx, rawGy, rawMag)

        val nms = nonMaxSuppression(gx, gy, mag, w, h)
        var edgeThreshold = computeAdaptiveEdgeThreshold(nms, w, h)
        if (edgeThreshold <= 1.5f) {
            val rawNms = nonMaxSuppression(rawGx, rawGy, rawMag, w, h)
            edgeThreshold = computeAdaptiveEdgeThreshold(rawNms, w, h)
            if (edgeThreshold <= 1.5f) return null
        }
        val borderBand = closeRadius + 3

        val candidates = ArrayList<ScoredCandidate>(256)

        // Strategy 0 (Primary): Border-Seeded Background Flood-Fill -> Complement Hull -> 4-corner quad
        val floodQuads = detectCandidatesViaBorderFloodFill(r, g, b, rawPaperScore, brightScore, model, w, h)
        for (quad in floodQuads) {
            val score = scoreCandidateQuad(
                quad = quad,
                borderEdgeMask = 0,
                gx = gx,
                gy = gy,
                mag = mag,
                rawGx = rawGx,
                rawGy = rawGy,
                rawMag = rawMag,
                rImg = rSmooth,
                gImg = gSmooth,
                bImg = bSmooth,
                lumaImg = lumaSmooth,
                paperScore = paperScore,
                rRawImg = rRawSmooth,
                gRawImg = gRawSmooth,
                bRawImg = bRawSmooth,
                rawPaperScore = rawPaperSmooth,
                borderBand = borderBand,
                model = model,
                edgeThreshold = edgeThreshold,
                w = w,
                h = h,
                fromFloodFill = true
            )
            if (score > 0f) {
                candidates.add(ScoredCandidate(quad, score, 0))
            }
        }

        // Strategy A: Oriented Hough Transform on heavily text-erased image
        val houghQuads = detectCandidatesViaHough(gx, gy, nms, edgeThreshold, w, h)
        for (cand in houghQuads) {
            val score = scoreCandidateQuad(
                quad = cand.quad,
                borderEdgeMask = cand.borderEdgeMask,
                gx = gx,
                gy = gy,
                mag = mag,
                rawGx = rawGx,
                rawGy = rawGy,
                rawMag = rawMag,
                rImg = rSmooth,
                gImg = gSmooth,
                bImg = bSmooth,
                lumaImg = lumaSmooth,
                paperScore = paperScore,
                rRawImg = rRawSmooth,
                gRawImg = gRawSmooth,
                bRawImg = bRawSmooth,
                rawPaperScore = rawPaperSmooth,
                borderBand = borderBand,
                model = model,
                edgeThreshold = edgeThreshold,
                w = w,
                h = h,
                fromFloodFill = false
            )
            if (score > 0f) {
                candidates.add(ScoredCandidate(cand.quad, score, cand.borderEdgeMask))
            }
        }

        // Strategy B: Bright-paper foreground segmentation + convex hull
        val segQuads = detectCandidatesViaSegmentation(paperScore, w, h)
        for (quad in segQuads) {
            val score = scoreCandidateQuad(
                quad = quad,
                borderEdgeMask = 0,
                gx = gx,
                gy = gy,
                mag = mag,
                rawGx = rawGx,
                rawGy = rawGy,
                rawMag = rawMag,
                rImg = rSmooth,
                gImg = gSmooth,
                bImg = bSmooth,
                lumaImg = lumaSmooth,
                paperScore = paperScore,
                rRawImg = rRawSmooth,
                gRawImg = gRawSmooth,
                bRawImg = bRawSmooth,
                rawPaperScore = rawPaperSmooth,
                borderBand = borderBand,
                model = model,
                edgeThreshold = edgeThreshold,
                w = w,
                h = h,
                fromFloodFill = false
            )
            if (score > 0f) {
                candidates.add(ScoredCandidate(quad, score, 0))
            }
        }

        val best = candidates.maxByOrNull { it.score } ?: return null
        if (best.score < 0.22f) return null

        val ordered = orderQuadClockwise(best.quad)
        // Only skip if ALL 4 edges are flush with frame AND there is no visible dark border background
        if (ordered.isFullPage(0.008f) && !model.hasDarkBorder) return null
        return ordered
    }

    /**
     * Rotates a normalized [DocumentQuad] clockwise by [rotationDeg] (0/90/180/270)
     * and re-orders vertices into canonical clockwise TL -> TR -> BR -> BL order.
     */
    fun rotateQuad(quad: DocumentQuad, rotationDeg: Int): DocumentQuad {
        val rot = ((rotationDeg % 360) + 360) % 360
        if (rot == 0) return orderQuadClockwise(quad)
        val mapped = quad.asList().map { pt -> rotatePointCw(pt, rot) }
        return orderPointsClockwise(mapped)
    }

    /**
     * Inverse of [rotateQuad]: maps a quad from rotated display space back to originalFile space.
     */
    fun unrotateQuad(quad: DocumentQuad, rotationDeg: Int): DocumentQuad {
        val invRot = ((360 - (rotationDeg % 360)) % 360 + 360) % 360
        return rotateQuad(quad, invRot)
    }

    private fun rotatePointCw(pt: NormalizedPoint, rotDeg: Int): NormalizedPoint {
        return when (rotDeg) {
            90 -> NormalizedPoint(1f - pt.y, pt.x).clamped()
            180 -> NormalizedPoint(1f - pt.x, 1f - pt.y).clamped()
            270 -> NormalizedPoint(pt.y, 1f - pt.x).clamped()
            else -> pt.clamped()
        }
    }

    /**
     * Computes ideal rectified rectangular dimensions (width, height) from a [DocumentQuad].
     */
    fun computeOutputDimensions(
        srcWidth: Int,
        srcHeight: Int,
        quad: DocumentQuad,
        maxOutputDim: Int = 2400
    ): Pair<Int, Int> {
        val tlx = quad.topLeft.x * srcWidth
        val tly = quad.topLeft.y * srcHeight
        val trx = quad.topRight.x * srcWidth
        val tryY = quad.topRight.y * srcHeight
        val brx = quad.bottomRight.x * srcWidth
        val bry = quad.bottomRight.y * srcHeight
        val blx = quad.bottomLeft.x * srcWidth
        val bly = quad.bottomLeft.y * srcHeight

        val widthTop = hypot((trx - tlx).toDouble(), (tryY - tly).toDouble())
        val widthBottom = hypot((brx - blx).toDouble(), (bry - bly).toDouble())
        val heightLeft = hypot((blx - tlx).toDouble(), (bly - tly).toDouble())
        val heightRight = hypot((brx - trx).toDouble(), (bry - tryY).toDouble())

        var outW = max(widthTop, widthBottom).coerceAtLeast(64.0)
        var outH = max(heightLeft, heightRight).coerceAtLeast(64.0)

        val maxSide = max(outW, outH)
        if (maxSide > maxOutputDim) {
            val ratio = maxOutputDim.toDouble() / maxSide
            outW *= ratio
            outH *= ratio
        }
        return outW.roundToInt().coerceAtLeast(64) to outH.roundToInt().coerceAtLeast(64)
    }

    /**
     * Applies high-quality perspective rectification to an Android [Bitmap].
     * Maps the 4 corners of [quad] cleanly onto a rectangular output bitmap.
     */
    fun rectifyBitmap(
        source: Bitmap,
        quad: DocumentQuad,
        maxOutputDim: Int = 2400
    ): Bitmap {
        val ordered = orderQuadClockwise(quad)
        if (ordered.isFullPage(0.008f) || !ordered.isConvex()) {
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val (outW, outH) = computeOutputDimensions(source.width, source.height, ordered, maxOutputDim)
        val srcPts = floatArrayOf(
            ordered.topLeft.x * source.width, ordered.topLeft.y * source.height,
            ordered.topRight.x * source.width, ordered.topRight.y * source.height,
            ordered.bottomRight.x * source.width, ordered.bottomRight.y * source.height,
            ordered.bottomLeft.x * source.width, ordered.bottomLeft.y * source.height
        )
        val dstPts = floatArrayOf(
            0f, 0f,
            outW.toFloat(), 0f,
            outW.toFloat(), outH.toFloat(),
            0f, outH.toFloat()
        )

        val matrix = Matrix()
        val ok = matrix.setPolyToPoly(srcPts, 0, dstPts, 0, 4)
        if (ok) {
            val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
            canvas.drawBitmap(source, matrix, paint)
            return out
        }

        val srcPixels = IntArray(source.width * source.height)
        source.getPixels(srcPixels, 0, source.width, 0, 0, source.width, source.height)
        val (dstPixels, rw, rh) = warpArgbBilinear(srcPixels, source.width, source.height, ordered, maxOutputDim)
        return Bitmap.createBitmap(dstPixels, rw, rh, Bitmap.Config.ARGB_8888)
    }

    /**
     * Pure-Kotlin perspective warp with bilinear interpolation (for JVM tests and fallback).
     */
    fun warpArgbBilinear(
        srcArgb: IntArray,
        srcW: Int,
        srcH: Int,
        quad: DocumentQuad,
        maxOutputDim: Int = 2400
    ): Triple<IntArray, Int, Int> {
        val ordered = orderQuadClockwise(quad)
        val (outW, outH) = computeOutputDimensions(srcW, srcH, ordered, maxOutputDim)
        val srcPts = doubleArrayOf(
            ordered.topLeft.x.toDouble() * srcW, ordered.topLeft.y.toDouble() * srcH,
            ordered.topRight.x.toDouble() * srcW, ordered.topRight.y.toDouble() * srcH,
            ordered.bottomRight.x.toDouble() * srcW, ordered.bottomRight.y.toDouble() * srcH,
            ordered.bottomLeft.x.toDouble() * srcW, ordered.bottomLeft.y.toDouble() * srcH
        )
        val dstPts = doubleArrayOf(
            0.0, 0.0,
            outW.toDouble(), 0.0,
            outW.toDouble(), outH.toDouble(),
            0.0, outH.toDouble()
        )
        val invH = solveHomography(dstPts, srcPts)
            ?: return Triple(srcArgb.copyOf(), srcW, srcH)

        val h0 = invH[0]; val h1 = invH[1]; val h2 = invH[2]
        val h3 = invH[3]; val h4 = invH[4]; val h5 = invH[5]
        val h6 = invH[6]; val h7 = invH[7]

        val out = IntArray(outW * outH)
        val maxX = srcW - 1
        val maxY = srcH - 1

        for (y in 0 until outH) {
            val rowOff = y * outW
            val hy = y + 0.5
            val baseX = h1 * hy + h2
            val baseY = h4 * hy + h5
            val baseW = h7 * hy + 1.0
            for (x in 0 until outW) {
                val hx = x + 0.5
                val denom = h6 * hx + baseW
                if (abs(denom) < 1e-9) {
                    out[rowOff + x] = 0xFFFFFFFF.toInt()
                    continue
                }
                val sx = (h0 * hx + baseX) / denom - 0.5
                val sy = (h3 * hx + baseY) / denom - 0.5

                val x0 = floor(sx).toInt().coerceIn(0, maxX)
                val y0 = floor(sy).toInt().coerceIn(0, maxY)
                val x1 = (x0 + 1).coerceAtMost(maxX)
                val y1 = (y0 + 1).coerceAtMost(maxY)
                val fx = (sx - x0).coerceIn(0.0, 1.0)
                val fy = (sy - y0).coerceIn(0.0, 1.0)

                val c00 = srcArgb[y0 * srcW + x0]
                val c10 = srcArgb[y0 * srcW + x1]
                val c01 = srcArgb[y1 * srcW + x0]
                val c11 = srcArgb[y1 * srcW + x1]

                val w00 = (1.0 - fx) * (1.0 - fy)
                val w10 = fx * (1.0 - fy)
                val w01 = (1.0 - fx) * fy
                val w11 = fx * fy

                val rr = (((c00 ushr 16) and 0xFF) * w00 +
                    ((c10 ushr 16) and 0xFF) * w10 +
                    ((c01 ushr 16) and 0xFF) * w01 +
                    ((c11 ushr 16) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val gg = (((c00 ushr 8) and 0xFF) * w00 +
                    ((c10 ushr 8) and 0xFF) * w10 +
                    ((c01 ushr 8) and 0xFF) * w01 +
                    ((c11 ushr 8) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val bb = ((c00 and 0xFF) * w00 +
                    (c10 and 0xFF) * w10 +
                    (c01 and 0xFF) * w01 +
                    (c11 and 0xFF) * w11).roundToInt().coerceIn(0, 255)

                out[rowOff + x] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
            }
        }
        return Triple(out, outW, outH)
    }

    /**
     * Solves 3x3 planar homography mapping 4 source points -> 4 destination points (h8 = 1).
     */
    fun solveHomography(src: DoubleArray, dst: DoubleArray): DoubleArray? {
        if (src.size < 8 || dst.size < 8) return null
        val a = Array(8) { DoubleArray(9) }
        for (i in 0 until 4) {
            val sx = src[i * 2]
            val sy = src[i * 2 + 1]
            val dx = dst[i * 2]
            val dy = dst[i * 2 + 1]

            val r1 = i * 2
            a[r1][0] = sx; a[r1][1] = sy; a[r1][2] = 1.0
            a[r1][3] = 0.0; a[r1][4] = 0.0; a[r1][5] = 0.0
            a[r1][6] = -dx * sx; a[r1][7] = -dx * sy; a[r1][8] = dx

            val r2 = r1 + 1
            a[r2][0] = 0.0; a[r2][1] = 0.0; a[r2][2] = 0.0
            a[r2][3] = sx; a[r2][4] = sy; a[r2][5] = 1.0
            a[r2][6] = -dy * sx; a[r2][7] = -dy * sy; a[r2][8] = dy
        }

        for (col in 0 until 8) {
            var pivot = col
            var maxVal = abs(a[col][col])
            for (row in col + 1 until 8) {
                val v = abs(a[row][col])
                if (v > maxVal) {
                    maxVal = v
                    pivot = row
                }
            }
            if (maxVal < 1e-10) return null
            if (pivot != col) {
                val tmp = a[col]
                a[col] = a[pivot]
                a[pivot] = tmp
            }
            val div = a[col][col]
            for (k in col until 9) a[col][k] /= div
            for (row in 0 until 8) {
                if (row == col) continue
                val factor = a[row][col]
                if (abs(factor) < 1e-12) continue
                for (k in col until 9) {
                    a[row][k] -= factor * a[col][k]
                }
            }
        }
        return DoubleArray(8) { a[it][8] }
    }

    /**
     * Orders 4 arbitrary points into canonical clockwise order:
     * Top-Left, Top-Right, Bottom-Right, Bottom-Left.
     */
    fun orderQuadClockwise(quad: DocumentQuad): DocumentQuad {
        return orderPointsClockwise(quad.asList())
    }

    fun orderPointsClockwise(points: List<NormalizedPoint>): DocumentQuad {
        require(points.size == 4)
        val clamped = points.map { it.clamped() }
        val cx = clamped.sumOf { it.x.toDouble() }.toFloat() / 4f
        val cy = clamped.sumOf { it.y.toDouble() }.toFloat() / 4f
        val sortedByAngle = clamped.sortedBy { atan2((it.y - cy).toDouble(), (it.x - cx).toDouble()) }
        var tlIdx = 0
        var bestSum = Float.MAX_VALUE
        for (i in 0 until 4) {
            val s = sortedByAngle[i].x + sortedByAngle[i].y
            if (s < bestSum) {
                bestSum = s
                tlIdx = i
            }
        }
        return DocumentQuad(
            topLeft = sortedByAngle[tlIdx],
            topRight = sortedByAngle[(tlIdx + 1) % 4],
            bottomRight = sortedByAngle[(tlIdx + 2) % 4],
            bottomLeft = sortedByAngle[(tlIdx + 3) % 4]
        )
    }

    // ==================== Internal CV Helpers ====================

    private data class PaperAppearanceModel(
        val paperScoreP80: Float,
        val paperBrightP80: Float,
        val paperR: Float,
        val paperG: Float,
        val paperB: Float,
        val borderBgScore: Float,
        val borderBrightBgScore: Float,
        val hasDarkBorder: Boolean,
        val isDarkMat: Boolean
    )

    private data class ComponentMaskAndHull(
        val mask: BooleanArray,
        val hull: List<Pair<Int, Int>>,
        val count: Int
    )

    private data class HoughLine(
        val thetaDeg: Int,
        val rho: Double,
        val votes: Double,
        val isBorder: Boolean = false
    ) {
        val cosT: Double = COS_LUT[((thetaDeg % 180) + 180) % 180]
        val sinT: Double = SIN_LUT[((thetaDeg % 180) + 180) % 180]
    }

    private data class RawCandidate(
        val quad: DocumentQuad,
        val borderEdgeMask: Int
    )

    private data class ScoredCandidate(
        val quad: DocumentQuad,
        val score: Float,
        val borderEdgeMask: Int
    )

    private fun estimatePaperAndBorderModel(
        r: FloatArray,
        g: FloatArray,
        b: FloatArray,
        luma: FloatArray,
        rawPaperScore: FloatArray,
        brightScore: FloatArray,
        w: Int,
        h: Int
    ): PaperAppearanceModel {
        // Sample center 60% of image to model bright paper pixels (ignoring dark text/headers)
        val x0 = (w * 0.20f).roundToInt()
        val x1 = (w * 0.80f).roundToInt()
        val y0 = (h * 0.20f).roundToInt()
        val y1 = (h * 0.80f).roundToInt()
        val hist = IntArray(256)
        val brightHist = IntArray(256)
        var centerCount = 0
        for (y in y0 until y1) {
            val row = y * w
            for (x in x0 until x1) {
                val idx = row + x
                hist[rawPaperScore[idx].roundToInt().coerceIn(0, 255)]++
                brightHist[brightScore[idx].roundToInt().coerceIn(0, 255)]++
                centerCount++
            }
        }
        val p80 = percentileFromHist(hist, centerCount, 0.80f).toFloat()
        val p70 = percentileFromHist(hist, centerCount, 0.70f).toFloat()
        val brightP80 = percentileFromHist(brightHist, centerCount, 0.80f).toFloat()

        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var pCnt = 0
        for (y in y0 until y1) {
            val row = y * w
            for (x in x0 until x1) {
                val idx = row + x
                if (rawPaperScore[idx] >= p70) {
                    sumR += r[idx]
                    sumG += g[idx]
                    sumB += b[idx]
                    pCnt++
                }
            }
        }
        val paperR = if (pCnt > 0) (sumR / pCnt).toFloat() else 235f
        val paperG = if (pCnt > 0) (sumG / pCnt).toFloat() else 235f
        val paperB = if (pCnt > 0) (sumB / pCnt).toFloat() else 235f

        // Sample outer 2px border ring to model background desk/mat
        val borderHist = IntArray(256)
        val borderBrightHist = IntArray(256)
        var borderCnt = 0
        var darkBorderCnt = 0
        val darkThresh = (p80 - 30f).coerceAtLeast(40f)
        for (y in 0 until h) {
            val row = y * w
            val isTopBot = (y <= 1 || y >= h - 2)
            if (isTopBot) {
                for (x in 0 until w) {
                    val idx = row + x
                    val ps = rawPaperScore[idx]
                    borderHist[ps.roundToInt().coerceIn(0, 255)]++
                    borderBrightHist[brightScore[idx].roundToInt().coerceIn(0, 255)]++
                    borderCnt++
                    if (ps < darkThresh) darkBorderCnt++
                }
            } else {
                for (x in intArrayOf(0, 1, w - 2, w - 1)) {
                    val idx = row + x
                    val ps = rawPaperScore[idx]
                    borderHist[ps.roundToInt().coerceIn(0, 255)]++
                    borderBrightHist[brightScore[idx].roundToInt().coerceIn(0, 255)]++
                    borderCnt++
                    if (ps < darkThresh) darkBorderCnt++
                }
            }
        }
        val bgP25 = percentileFromHist(borderHist, borderCnt, 0.25f).toFloat()
        val bgBrightP25 = percentileFromHist(borderBrightHist, borderCnt, 0.25f).toFloat()
        val hasDarkBorder = borderCnt > 0 && (darkBorderCnt.toFloat() / borderCnt) >= 0.08f
        val isDarkMat = hasDarkBorder && bgBrightP25 < 65f && (brightP80 - bgBrightP25) >= 80f
        return PaperAppearanceModel(
            paperScoreP80 = p80,
            paperBrightP80 = brightP80,
            paperR = paperR,
            paperG = paperG,
            paperB = paperB,
            borderBgScore = bgP25,
            borderBrightBgScore = bgBrightP25,
            hasDarkBorder = hasDarkBorder,
            isDarkMat = isDarkMat
        )
    }

    private fun erodeBgMask3x3(rawBg: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = BooleanArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (!rawBg[row + x]) continue
                var ok = true
                var dy = -1
                while (dy <= 1 && ok) {
                    val ny = y + dy
                    if (ny in 0 until h) {
                        val nrow = ny * w
                        var dx = -1
                        while (dx <= 1) {
                            val nx = x + dx
                            if (nx in 0 until w && !rawBg[nrow + nx]) {
                                ok = false
                                break
                            }
                            dx++
                        }
                    }
                    dy++
                }
                if (ok) out[row + x] = true
            }
        }
        return out
    }

    private fun dilateBgConstrained3x3(coreBg: BooleanArray, rawBg: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = coreBg.copyOf()
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (out[idx] || !rawBg[idx]) continue
                if (x == 0 || x == w - 1 || y == 0 || y == h - 1) {
                    out[idx] = true
                    continue
                }
                var found = false
                var dy = -1
                while (dy <= 1 && !found) {
                    val nrow = (y + dy) * w
                    var dx = -1
                    while (dx <= 1) {
                        if (coreBg[nrow + x + dx]) {
                            found = true
                            break
                        }
                        dx++
                    }
                    dy++
                }
                if (found) out[idx] = true
            }
        }
        return out
    }

    private fun percentileFromHist(hist: IntArray, total: Int, p: Float): Int {
        if (total <= 0) return 180
        val target = (total * p).roundToInt().coerceIn(1, total)
        var acc = 0
        for (i in 0..255) {
            acc += hist[i]
            if (acc >= target) return i
        }
        return 255
    }

    /**
     * Strategy 0 (Primary): Anti-leak Border-Seeded Background Flood-Fill.
     * Seeds BFS from non-paper pixels on the 4 image borders through a 3x3-eroded background mask
     * so thin printed borders and cross-edge red/blue stamps never leak into the paper interior.
     */
    private fun detectCandidatesViaBorderFloodFill(
        r: FloatArray,
        g: FloatArray,
        b: FloatArray,
        rawPaperScore: FloatArray,
        brightScore: FloatArray,
        model: PaperAppearanceModel,
        w: Int,
        h: Int
    ): List<DocumentQuad> {
        val isDarkMat = model.isDarkMat
        val scoreArr = if (isDarkMat) brightScore else rawPaperScore
        val bgRef = if (isDarkMat) model.borderBrightBgScore else model.borderBgScore
        val paperRef = if (isDarkMat) model.paperBrightP80 else model.paperScoreP80
        val gap = paperRef - bgRef
        if (gap < 18f) return emptyList()

        val n = w * h
        val minDim = min(w, h).toFloat()
        val results = ArrayList<DocumentQuad>(3)
        val ratios = if (isDarkMat) {
            floatArrayOf(0.25f, 0.35f, 0.45f)
        } else {
            floatArrayOf(0.40f, 0.55f, 0.68f)
        }

        val rawBg = BooleanArray(n)
        val coreBg = BooleanArray(n)
        val queue = IntArray(n)

        for (ratio in ratios) {
            val thresh = bgRef + gap * ratio
            val maxColorDist = (gap * 1.4f).coerceIn(55f, 150f)

            if (isDarkMat) {
                for (i in 0 until n) {
                    rawBg[i] = scoreArr[i] < thresh
                }
            } else {
                val pCut = model.paperScoreP80 - 15f
                for (i in 0 until n) {
                    val sv = scoreArr[i]
                    rawBg[i] = if (sv < thresh) {
                        true
                    } else if (sv < pCut) {
                        val colorDist = abs(r[i] - model.paperR) + abs(g[i] - model.paperG) + abs(b[i] - model.paperB)
                        colorDist > maxColorDist
                    } else {
                        false
                    }
                }
            }

            val erodedBg = erodeBgMask3x3(rawBg, w, h)
            coreBg.fill(false)
            var head = 0
            var tail = 0

            fun trySeed(idx: Int) {
                if (erodedBg[idx] && !coreBg[idx]) {
                    coreBg[idx] = true
                    queue[tail++] = idx
                }
            }

            for (x in 0 until w) {
                trySeed(x)
                trySeed((h - 1) * w + x)
            }
            for (y in 1 until h - 1) {
                trySeed(y * w)
                trySeed(y * w + (w - 1))
            }

            if (tail == 0) continue

            while (head < tail) {
                val idx = queue[head++]
                val x = idx % w
                val y = idx / w
                if (x > 0) trySeed(idx - 1)
                if (x < w - 1) trySeed(idx + 1)
                if (y > 0) trySeed(idx - w)
                if (y < h - 1) trySeed(idx + w)
            }

            val isBg = dilateBgConstrained3x3(coreBg, rawBg, w, h)
            var bgCount = 0
            for (i in 0 until n) if (isBg[i]) bgCount++
            if (bgCount < (n * 0.005).toInt() || bgCount > (n * 0.85).toInt()) continue

            val fgMask = BooleanArray(n) { !isBg[it] }
            val hull = largestCentralComponentHull(fgMask, w, h, maxAreaRatio = 0.995) ?: continue
            if (hull.size < 4) continue
            val quadPx = simplifyConvexHullToQuad(hull) ?: continue
            val q = orderPointsClockwise(
                quadPx.map { NormalizedPoint(it.first.toFloat() / w, it.second.toFloat() / h) }
            )
            if (isGeometricallyValidQuad(q, w, h, minDim)) {
                results.add(q)
            }
        }
        return results
    }

    private fun downscaleArea(argb: IntArray, srcW: Int, srcH: Int, maxDim: Int): Triple<Int, Int, IntArray> {
        val scale = maxDim.toFloat() / max(srcW, srcH).toFloat()
        val dstW = max(32, (srcW * scale).roundToInt())
        val dstH = max(32, (srcH * scale).roundToInt())
        val out = IntArray(dstW * dstH)
        val xRatio = srcW.toFloat() / dstW
        val yRatio = srcH.toFloat() / dstH

        for (y in 0 until dstH) {
            val sy0 = (y * yRatio).toInt().coerceIn(0, srcH - 1)
            val sy1 = max(sy0 + 1, ((y + 1) * yRatio).toInt().coerceAtMost(srcH))
            for (x in 0 until dstW) {
                val sx0 = (x * xRatio).toInt().coerceIn(0, srcW - 1)
                val sx1 = max(sx0 + 1, ((x + 1) * xRatio).toInt().coerceAtMost(srcW))
                var rs = 0
                var gs = 0
                var bs = 0
                var cnt = 0
                for (sy in sy0 until sy1) {
                    val rowOff = sy * srcW
                    for (sx in sx0 until sx1) {
                        val c = argb[rowOff + sx]
                        rs += (c ushr 16) and 0xFF
                        gs += (c ushr 8) and 0xFF
                        bs += c and 0xFF
                        cnt++
                    }
                }
                if (cnt > 0) {
                    out[y * dstW + x] = (0xFF shl 24) or ((rs / cnt) shl 16) or ((gs / cnt) shl 8) or (bs / cnt)
                }
            }
        }
        return Triple(dstW, dstH, out)
    }

    private fun morphCloseSeparable(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val tmp1 = FloatArray(w * h)
        val dilated = FloatArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var m = -1f
                val x0 = max(0, x - radius)
                val x1 = min(w - 1, x + radius)
                for (k in x0..x1) {
                    val v = src[row + k]
                    if (v > m) m = v
                }
                tmp1[row + x] = m
            }
        }
        for (y in 0 until h) {
            val y0 = max(0, y - radius)
            val y1 = min(h - 1, y + radius)
            for (x in 0 until w) {
                var m = -1f
                for (k in y0..y1) {
                    val v = tmp1[k * w + x]
                    if (v > m) m = v
                }
                dilated[y * w + x] = m
            }
        }

        val tmp2 = FloatArray(w * h)
        val closed = FloatArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var m = 1e9f
                val x0 = max(0, x - radius)
                val x1 = min(w - 1, x + radius)
                for (k in x0..x1) {
                    val v = dilated[row + k]
                    if (v < m) m = v
                }
                tmp2[row + x] = m
            }
        }
        for (y in 0 until h) {
            val y0 = max(0, y - radius)
            val y1 = min(h - 1, y + radius)
            for (x in 0 until w) {
                var m = 1e9f
                for (k in y0..y1) {
                    val v = tmp2[k * w + x]
                    if (v < m) m = v
                }
                closed[y * w + x] = m
            }
        }
        return closed
    }

    private fun boxBlur3x3(src: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val ym = max(0, y - 1) * w
            val yc = y * w
            val yp = min(h - 1, y + 1) * w
            for (x in 0 until w) {
                val xm = max(0, x - 1)
                val xp = min(w - 1, x + 1)
                val sum = src[ym + xm] + src[ym + x] * 2f + src[ym + xp] +
                    src[yc + xm] * 2f + src[yc + x] * 4f + src[yc + xp] * 2f +
                    src[yp + xm] + src[yp + x] * 2f + src[yp + xp]
                out[yc + x] = sum * (1f / 16f)
            }
        }
        return out
    }

    private fun computeCombinedSobel(
        r: FloatArray,
        g: FloatArray,
        b: FloatArray,
        luma: FloatArray,
        w: Int,
        h: Int,
        outGx: FloatArray,
        outGy: FloatArray,
        outMag: FloatArray
    ) {
        for (y in 1 until h - 1) {
            val ym = (y - 1) * w
            val yc = y * w
            val yp = (y + 1) * w
            for (x in 1 until w - 1) {
                val xm = x - 1
                val xp = x + 1

                val rx = (r[ym + xp] + 2f * r[yc + xp] + r[yp + xp]) - (r[ym + xm] + 2f * r[yc + xm] + r[yp + xm])
                val ry = (r[yp + xm] + 2f * r[yp + x] + r[yp + xp]) - (r[ym + xm] + 2f * r[ym + x] + r[ym + xp])
                val r2 = rx * rx + ry * ry

                val gxC = (g[ym + xp] + 2f * g[yc + xp] + g[yp + xp]) - (g[ym + xm] + 2f * g[yc + xm] + g[yp + xm])
                val gyC = (g[yp + xm] + 2f * g[yp + x] + g[yp + xp]) - (g[ym + xm] + 2f * g[ym + x] + g[ym + xp])
                val g2 = gxC * gxC + gyC * gyC

                val bx = (b[ym + xp] + 2f * b[yc + xp] + b[yp + xp]) - (b[ym + xm] + 2f * b[yc + xm] + b[yp + xm])
                val by = (b[yp + xm] + 2f * b[yp + x] + b[yp + xp]) - (b[ym + xm] + 2f * b[ym + x] + b[ym + xp])
                val b2 = bx * bx + by * by

                val lx = (luma[ym + xp] + 2f * luma[yc + xp] + luma[yp + xp]) - (luma[ym + xm] + 2f * luma[yc + xm] + luma[yp + xm])
                val ly = (luma[yp + xm] + 2f * luma[yp + x] + luma[yp + xp]) - (luma[ym + xm] + 2f * luma[ym + x] + luma[ym + xp])
                val l2 = (lx * lx + ly * ly) * 1.15f

                var bestGx = lx
                var bestGy = ly
                var bestSq = l2
                if (r2 > bestSq) { bestSq = r2; bestGx = rx; bestGy = ry }
                if (g2 > bestSq) { bestSq = g2; bestGx = gxC; bestGy = gyC }
                if (b2 > bestSq) { bestSq = b2; bestGx = bx; bestGy = by }

                val idx = yc + x
                outGx[idx] = bestGx * 0.25f
                outGy[idx] = bestGy * 0.25f
                outMag[idx] = sqrt(bestGx * bestGx + bestGy * bestGy) * 0.25f
            }
        }
    }

    private fun nonMaxSuppression(
        gx: FloatArray,
        gy: FloatArray,
        mag: FloatArray,
        w: Int,
        h: Int
    ): FloatArray {
        val nms = FloatArray(w * h)
        for (y in 2 until h - 2) {
            val row = y * w
            for (x in 2 until w - 2) {
                val idx = row + x
                val m = mag[idx]
                if (m < 2.5f) continue
                var deg = atan2(gy[idx].toDouble(), gx[idx].toDouble()) * 180.0 / PI
                if (deg < 0) deg += 180.0

                val n1: Float
                val n2: Float
                when {
                    deg < 22.5 || deg >= 157.5 -> {
                        n1 = mag[idx - 1]
                        n2 = mag[idx + 1]
                    }
                    deg < 67.5 -> {
                        n1 = mag[idx - w - 1]
                        n2 = mag[idx + w + 1]
                    }
                    deg < 112.5 -> {
                        n1 = mag[idx - w]
                        n2 = mag[idx + w]
                    }
                    else -> {
                        n1 = mag[idx - w + 1]
                        n2 = mag[idx + w - 1]
                    }
                }
                if (m >= n1 && m >= n2) {
                    nms[idx] = m
                }
            }
        }
        return nms
    }

    private fun computeAdaptiveEdgeThreshold(nms: FloatArray, w: Int, h: Int): Float {
        val hist = IntArray(256)
        var nonZero = 0
        for (y in 2 until h - 2) {
            val row = y * w
            for (x in 2 until w - 2) {
                val v = nms[row + x]
                if (v >= 3f) {
                    val bin = v.toInt().coerceIn(0, 255)
                    hist[bin]++
                    nonZero++
                }
            }
        }
        if (nonZero < 30) return 0f
        val target = (nonZero * 0.55f).toInt()
        var acc = 0
        for (bin in 0..255) {
            acc += hist[bin]
            if (acc >= target) {
                return bin.toFloat().coerceIn(4f, 22f)
            }
        }
        return 8f
    }

    private fun detectCandidatesViaHough(
        gx: FloatArray,
        gy: FloatArray,
        nms: FloatArray,
        edgeThreshold: Float,
        w: Int,
        h: Int
    ): List<RawCandidate> {
        val diag = ceilDiag(w, h)
        val rhoBins = diag * 2 + 1
        val acc = FloatArray(ANGLE_BINS * rhoBins)
        val angleWeights = floatArrayOf(0.35f, 0.65f, 0.9f, 1.0f, 0.9f, 0.65f, 0.35f)

        for (y in 2 until h - 2) {
            val row = y * w
            for (x in 2 until w - 2) {
                val idx = row + x
                val m = nms[idx]
                if (m < edgeThreshold) continue
                val weight = sqrt(m.toDouble()).toFloat()
                var thetaDeg = (atan2(gy[idx].toDouble(), gx[idx].toDouble()) * 180.0 / PI).roundToInt() % 180
                if (thetaDeg < 0) thetaDeg += 180

                for (dt in -3..3) {
                    val t = (thetaDeg + dt + 180) % 180
                    val rho = x * COS_LUT[t] + y * SIN_LUT[t]
                    val rBin = (rho.roundToInt() + diag).coerceIn(0, rhoBins - 1)
                    acc[t * rhoBins + rBin] += weight * angleWeights[dt + 3]
                }
            }
        }

        val thetaSuppress = 6
        val rhoSuppress = max(5, (min(w, h) * 0.04).roundToInt())
        val rawPeaks = ArrayList<HoughLine>(64)

        val minVotes = min(w, h) * 0.16f
        for (t in 0 until ANGLE_BINS) {
            val tOff = t * rhoBins
            for (r in 1 until rhoBins - 1) {
                val v = acc[tOff + r]
                if (v < minVotes) continue
                if (v >= acc[tOff + r - 1] && v >= acc[tOff + r + 1]) {
                    rawPeaks.add(HoughLine(t, (r - diag).toDouble(), v.toDouble()))
                }
            }
        }
        rawPeaks.sortByDescending { it.votes }

        val lines = ArrayList<HoughLine>(64)
        var horizCount = 0
        var vertCount = 0
        var otherCount = 0
        for (cand in rawPeaks) {
            val isHoriz = angularDiff180(cand.thetaDeg, 90) <= 32
            val isVert = angularDiff180(cand.thetaDeg, 0) <= 32
            if (isHoriz && horizCount >= 26) continue
            if (isVert && vertCount >= 26) continue
            if (!isHoriz && !isVert && otherCount >= 14) continue

            var suppressed = false
            for (kept in lines) {
                val dTheta = angularDiff180(cand.thetaDeg, kept.thetaDeg)
                if (dTheta <= thetaSuppress) {
                    val sameDir = abs(cand.thetaDeg - kept.thetaDeg) <= thetaSuppress
                    val dRho = if (sameDir) abs(cand.rho - kept.rho) else abs(cand.rho + kept.rho)
                    if (dRho <= rhoSuppress) {
                        suppressed = true
                        break
                    }
                }
            }
            if (!suppressed) {
                lines.add(cand)
                if (isHoriz) horizCount++ else if (isVert) vertCount++ else otherCount++
                if (lines.size >= 66) break
            }
        }

        if (lines.size < 2) return emptyList()

        val result = ArrayList<RawCandidate>(128)
        collectQuadsFromFamilies(lines, baseHorizNormalDeg = 90, w = w, h = h, out = result)

        val strongest = lines.first()
        val distToAxis = min(angularDiff180(strongest.thetaDeg, 0), angularDiff180(strongest.thetaDeg, 90))
        if (distToAxis in 18..45) {
            collectQuadsFromFamilies(lines, baseHorizNormalDeg = strongest.thetaDeg, w = w, h = h, out = result)
        }

        return result
    }

    private fun collectQuadsFromFamilies(
        lines: List<HoughLine>,
        baseHorizNormalDeg: Int,
        w: Int,
        h: Int,
        out: MutableList<RawCandidate>
    ) {
        val baseVertNormalDeg = (baseHorizNormalDeg + 90) % 180
        val cx = w * 0.5
        val cy = h * 0.5
        val maxAngleTol = 30

        val horizLines = lines.filter { angularDiff180(it.thetaDeg, baseHorizNormalDeg) <= maxAngleTol }
        val vertLines = lines.filter { angularDiff180(it.thetaDeg, baseVertNormalDeg) <= maxAngleTol }

        val refHx = COS_LUT[baseHorizNormalDeg]
        val refHy = SIN_LUT[baseHorizNormalDeg]
        val refVx = COS_LUT[baseVertNormalDeg]
        val refVy = SIN_LUT[baseVertNormalDeg]

        fun signedOffset(line: HoughLine, rx: Double, ry: Double): Double {
            val dot = line.cosT * rx + line.sinT * ry
            val sign = if (dot >= 0.0) 1.0 else -1.0
            val nx = line.cosT * sign
            val ny = line.sinT * sign
            val r = line.rho * sign
            return r - (cx * nx + cy * ny)
        }

        val topLines = horizLines
            .filter { signedOffset(it, refHx, refHy) < h * 0.05 }
            .sortedByDescending { it.votes }
            .take(12)
            .toMutableList()
        val botLines = horizLines
            .filter { signedOffset(it, refHx, refHy) > -h * 0.05 }
            .sortedByDescending { it.votes }
            .take(12)
            .toMutableList()

        val leftLines = vertLines
            .filter { signedOffset(it, refVx, refVy) < w * 0.05 }
            .sortedByDescending { it.votes }
            .take(12)
            .toMutableList()
        val rightLines = vertLines
            .filter { signedOffset(it, refVx, refVy) > -w * 0.05 }
            .sortedByDescending { it.votes }
            .take(12)
            .toMutableList()

        if (baseHorizNormalDeg == 90) {
            topLines.add(HoughLine(90, 0.0, 0.0, isBorder = true))
            botLines.add(HoughLine(90, (h - 1).toDouble(), 0.0, isBorder = true))
            leftLines.add(HoughLine(0, 0.0, 0.0, isBorder = true))
            rightLines.add(HoughLine(0, (w - 1).toDouble(), 0.0, isBorder = true))
        }

        val invW = 1f / w
        val invH = 1f / h
        val minDim = min(w, h).toFloat()

        for (tlLine in topLines) {
            for (blLine in botLines) {
                if (tlLine === blLine) continue
                for (lLine in leftLines) {
                    for (rLine in rightLines) {
                        if (lLine === rLine) continue
                        val borderCount = (if (tlLine.isBorder) 1 else 0) +
                            (if (blLine.isBorder) 1 else 0) +
                            (if (lLine.isBorder) 1 else 0) +
                            (if (rLine.isBorder) 1 else 0)
                        if (borderCount >= 3) continue

                        val pTL = intersectLines(tlLine, lLine) ?: continue
                        val pTR = intersectLines(tlLine, rLine) ?: continue
                        val pBR = intersectLines(blLine, rLine) ?: continue
                        val pBL = intersectLines(blLine, lLine) ?: continue

                        val padX = w * 0.03
                        val padY = h * 0.03
                        if (!inBounds(pTL, w, h, padX, padY) ||
                            !inBounds(pTR, w, h, padX, padY) ||
                            !inBounds(pBR, w, h, padX, padY) ||
                            !inBounds(pBL, w, h, padX, padY)
                        ) continue

                        val q = DocumentQuad(
                            topLeft = NormalizedPoint((pTL.first * invW).toFloat(), (pTL.second * invH).toFloat()).clamped(),
                            topRight = NormalizedPoint((pTR.first * invW).toFloat(), (pTR.second * invH).toFloat()).clamped(),
                            bottomRight = NormalizedPoint((pBR.first * invW).toFloat(), (pBR.second * invH).toFloat()).clamped(),
                            bottomLeft = NormalizedPoint((pBL.first * invW).toFloat(), (pBL.second * invH).toFloat()).clamped()
                        )
                        if (!isGeometricallyValidQuad(q, w, h, minDim)) continue

                        val mask = (if (tlLine.isBorder) 1 else 0) or
                            (if (rLine.isBorder) 2 else 0) or
                            (if (blLine.isBorder) 4 else 0) or
                            (if (lLine.isBorder) 8 else 0)
                        out.add(RawCandidate(q, mask))
                    }
                }
            }
        }
    }

    private fun detectCandidatesViaSegmentation(
        paperScore: FloatArray,
        w: Int,
        h: Int
    ): List<DocumentQuad> {
        val n = w * h
        val hist = IntArray(256)
        for (i in 0 until n) {
            val bin = paperScore[i].roundToInt().coerceIn(0, 255)
            hist[bin]++
        }
        val otsu = computeOtsuThreshold(hist, n)
        val thresholds = listOf(otsu.toFloat(), (otsu - 16).coerceAtLeast(30).toFloat(), (otsu + 14).coerceAtMost(235).toFloat())
        val results = ArrayList<DocumentQuad>(3)
        val minDim = min(w, h).toFloat()

        for (thresh in thresholds) {
            val mask = BooleanArray(n) { paperScore[it] >= thresh }
            val hull = largestCentralComponentHull(mask, w, h, maxAreaRatio = 0.992) ?: continue
            if (hull.size < 4) continue
            val quadPx = simplifyConvexHullToQuad(hull) ?: continue
            val q = orderPointsClockwise(
                quadPx.map { NormalizedPoint(it.first.toFloat() / w, it.second.toFloat() / h) }
            )
            if (isGeometricallyValidQuad(q, w, h, minDim)) {
                results.add(q)
            }
        }
        return results
    }

    private fun computeOtsuThreshold(hist: IntArray, total: Int): Int {
        var sum = 0.0
        for (t in 0..255) sum += t * hist[t]
        var sumB = 0.0
        var wB = 0
        var maxVar = -1.0
        var bestT = 128
        for (t in 0..255) {
            wB += hist[t]
            if (wB == 0) continue
            val wF = total - wB
            if (wF == 0) break
            sumB += t * hist[t]
            val mB = sumB / wB
            val mF = (sum - sumB) / wF
            val diff = mB - mF
            val between = wB.toDouble() * wF.toDouble() * diff * diff
            if (between > maxVar) {
                maxVar = between
                bestT = t
            }
        }
        return bestT
    }

    private fun largestCentralComponentMaskAndHull(
        mask: BooleanArray,
        w: Int,
        h: Int,
        maxAreaRatio: Double = 0.992
    ): ComponentMaskAndHull? {
        val n = w * h
        val visited = BooleanArray(n)
        val queue = IntArray(n)
        val minArea = (n * 0.14).toInt()
        val maxArea = (n * maxAreaRatio).toInt()

        var bestBoundary: List<Pair<Int, Int>>? = null
        var bestPixels: IntArray? = null
        var bestCount = 0
        var bestScore = -1.0

        for (startY in 0 until h) {
            val row = startY * w
            for (startX in 0 until w) {
                val startIdx = row + startX
                if (!mask[startIdx] || visited[startIdx]) continue

                var head = 0
                var tail = 0
                queue[tail++] = startIdx
                visited[startIdx] = true

                var count = 0
                var sumX = 0L
                var sumY = 0L
                val boundary = ArrayList<Pair<Int, Int>>(512)

                while (head < tail) {
                    val idx = queue[head++]
                    val x = idx % w
                    val y = idx / w
                    count++
                    sumX += x
                    sumY += y

                    var isEdge = false
                    if (x > 0) {
                        val ni = idx - 1
                        if (mask[ni]) {
                            if (!visited[ni]) { visited[ni] = true; queue[tail++] = ni }
                        } else isEdge = true
                    } else isEdge = true
                    if (x < w - 1) {
                        val ni = idx + 1
                        if (mask[ni]) {
                            if (!visited[ni]) { visited[ni] = true; queue[tail++] = ni }
                        } else isEdge = true
                    } else isEdge = true
                    if (y > 0) {
                        val ni = idx - w
                        if (mask[ni]) {
                            if (!visited[ni]) { visited[ni] = true; queue[tail++] = ni }
                        } else isEdge = true
                    } else isEdge = true
                    if (y < h - 1) {
                        val ni = idx + w
                        if (mask[ni]) {
                            if (!visited[ni]) { visited[ni] = true; queue[tail++] = ni }
                        } else isEdge = true
                    } else isEdge = true

                    if (isEdge) {
                        boundary.add(x to y)
                    }
                }

                if (count in minArea..maxArea && boundary.size >= 16) {
                    val cx = sumX.toDouble() / count / w
                    val cy = sumY.toDouble() / count / h
                    val centerDist = hypot(cx - 0.5, cy - 0.5)
                    val score = count.toDouble() * (1.15 - centerDist)
                    if (score > bestScore) {
                        bestScore = score
                        bestBoundary = boundary
                        bestCount = count
                        bestPixels = queue.copyOfRange(0, tail)
                    }
                }
            }
        }
        val pts = bestBoundary ?: return null
        val pix = bestPixels ?: return null
        val compMask = BooleanArray(n)
        for (idx in pix) compMask[idx] = true
        return ComponentMaskAndHull(compMask, convexHull(pts), bestCount)
    }

    private fun largestCentralComponentHull(
        mask: BooleanArray,
        w: Int,
        h: Int,
        maxAreaRatio: Double = 0.992
    ): List<Pair<Int, Int>>? {
        return largestCentralComponentMaskAndHull(mask, w, h, maxAreaRatio)?.hull
    }

    private fun convexHull(points: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
        if (points.size <= 3) return points
        val sorted = points.sortedWith(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
        val lower = ArrayList<Pair<Int, Int>>()
        for (p in sorted) {
            while (lower.size >= 2 && crossInt(lower[lower.size - 2], lower[lower.size - 1], p) <= 0L) {
                lower.removeAt(lower.lastIndex)
            }
            lower.add(p)
        }
        val upper = ArrayList<Pair<Int, Int>>()
        for (i in sorted.lastIndex downTo 0) {
            val p = sorted[i]
            while (upper.size >= 2 && crossInt(upper[upper.size - 2], upper[upper.size - 1], p) <= 0L) {
                upper.removeAt(upper.lastIndex)
            }
            upper.add(p)
        }
        lower.removeAt(lower.lastIndex)
        upper.removeAt(upper.lastIndex)
        lower.addAll(upper)
        return lower
    }

    private fun crossInt(o: Pair<Int, Int>, a: Pair<Int, Int>, b: Pair<Int, Int>): Long {
        return (a.first - o.first).toLong() * (b.second - o.second).toLong() -
            (a.second - o.second).toLong() * (b.first - o.first).toLong()
    }

    private fun simplifyConvexHullToQuad(hull: List<Pair<Int, Int>>): List<Pair<Int, Int>>? {
        if (hull.size < 4) return null
        val poly = hull.toMutableList()
        while (poly.size > 4) {
            var minArea = Long.MAX_VALUE
            var removeIdx = 0
            val m = poly.size
            for (i in 0 until m) {
                val prev = poly[(i - 1 + m) % m]
                val curr = poly[i]
                val next = poly[(i + 1) % m]
                val area2 = abs(crossInt(prev, curr, next))
                if (area2 < minArea) {
                    minArea = area2
                    removeIdx = i
                }
            }
            poly.removeAt(removeIdx)
        }
        return poly
    }

    private fun isGeometricallyValidQuad(
        quad: DocumentQuad,
        w: Int,
        h: Int,
        minDim: Float
    ): Boolean {
        if (!quad.isConvex()) return false
        val areaRatio = quad.area()
        if (areaRatio < 0.14f || areaRatio > 0.995f) return false

        val pts = listOf(
            quad.topLeft.x * w to quad.topLeft.y * h,
            quad.topRight.x * w to quad.topRight.y * h,
            quad.bottomRight.x * w to quad.bottomRight.y * h,
            quad.bottomLeft.x * w to quad.bottomLeft.y * h
        )
        val sides = FloatArray(4)
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            sides[i] = hypot((b.first - a.first).toDouble(), (b.second - a.second).toDouble()).toFloat()
            if (sides[i] < minDim * 0.24f) return false
        }

        val horizRatio = min(sides[0], sides[2]) / max(sides[0], sides[2])
        val vertRatio = min(sides[1], sides[3]) / max(sides[1], sides[3])
        if (horizRatio < 0.50f || vertRatio < 0.50f) return false

        for (i in 0 until 4) {
            val prev = pts[(i + 3) % 4]
            val curr = pts[i]
            val next = pts[(i + 1) % 4]
            val v1x = prev.first - curr.first
            val v1y = prev.second - curr.second
            val v2x = next.first - curr.first
            val v2y = next.second - curr.second
            val denom = hypot(v1x.toDouble(), v1y.toDouble()) * hypot(v2x.toDouble(), v2y.toDouble())
            if (denom < 1e-4) return false
            val cosA = ((v1x * v2x + v1y * v2y) / denom).coerceIn(-1.0, 1.0)
            val angleDeg = acos(cosA) * 180.0 / PI
            if (angleDeg < 55.0 || angleDeg > 125.0) return false
        }
        return true
    }

    /**
     * Upgraded unified multi-cue scorer:
     * - Signed outward-to-inward polarity (inside must be more paper-like than outside).
     * - Outside-is-Paper Rejection: heavily penalizes any edge whose exterior band is still white paper
     *   (eliminates interior text blocks, red header rules, and table borders).
     * - High-coverage edge-hugging support: only edges truly flush with frame (<= 1.5px) are treated
     *   as frame borders, with neutral support rather than harsh penalties.
     */
    private fun scoreCandidateQuad(
        quad: DocumentQuad,
        borderEdgeMask: Int,
        gx: FloatArray,
        gy: FloatArray,
        mag: FloatArray,
        rawGx: FloatArray,
        rawGy: FloatArray,
        rawMag: FloatArray,
        rImg: FloatArray,
        gImg: FloatArray,
        bImg: FloatArray,
        lumaImg: FloatArray,
        paperScore: FloatArray,
        rRawImg: FloatArray,
        gRawImg: FloatArray,
        bRawImg: FloatArray,
        rawPaperScore: FloatArray,
        borderBand: Int,
        model: PaperAppearanceModel,
        edgeThreshold: Float,
        w: Int,
        h: Int,
        fromFloodFill: Boolean
    ): Float {
        val ordered = orderQuadClockwise(quad)
        val pts = listOf(
            ordered.topLeft.x * w to ordered.topLeft.y * h,
            ordered.topRight.x * w to ordered.topRight.y * h,
            ordered.bottomRight.x * w to ordered.bottomRight.y * h,
            ordered.bottomLeft.x * w to ordered.bottomLeft.y * h
        )
        val cx = pts.sumOf { it.first.toDouble() }.toFloat() * 0.25f
        val cy = pts.sumOf { it.second.toDouble() }.toFloat() * 0.25f

        val samplesPerSide = 44
        val sideScores = FloatArray(4)
        var totalContrastBonus = 0f
        var realSideCount = 0
        var effectiveBorderMask = borderEdgeMask
        var outsidePaperPenaltyAcc = 1f

        val paperLikeMinScore = model.paperScoreP80 - 24f

        for (s in 0 until 4) {
            val a = pts[s]
            val b = pts[(s + 1) % 4]
            val flushFrame = isEdgeFlushWithFrame(a, b, w, h)
            val isBorder = (((borderEdgeMask ushr s) and 1) != 0) || flushFrame
            if (isBorder) effectiveBorderMask = effectiveBorderMask or (1 shl s)
            val dx = b.first - a.first
            val dy = b.second - a.second
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (len < 10f) return 0f

            if (isBorder) {
                // Flush frame edge: neutral support so 1..2 flush edges on high-coverage docs are not killed
                sideScores[s] = 0.72f
                totalContrastBonus += 0.55f
                continue
            }

            // Unit normal pointing INWARD toward quad center
            var nx = -dy / len
            var ny = dx / len
            val midX = (a.first + b.first) * 0.5f
            val midY = (a.second + b.second) * 0.5f
            if (nx * (cx - midX) + ny * (cy - midY) < 0f) {
                nx = -nx
                ny = -ny
            }

            var alignedSum = 0f
            var hitCount = 0
            val thirdHits = IntArray(3)
            val thirdCounts = IntArray(3)
            var contrastSum = 0f
            var contrastSamples = 0
            var outsidePaperHits = 0
            var outsidePaperChecks = 0

            for (k in 0 until samplesPerSide) {
                val t = 0.05f + 0.90f * (k.toFloat() / (samplesPerSide - 1))
                val px = a.first + dx * t
                val py = a.second + dy * t
                val thirdIdx = ((k * 3) / samplesPerSide).coerceIn(0, 2)
                thirdCounts[thirdIdx]++

                var bestAligned = 0f
                for (off in -2..2) {
                    val sx = (px + nx * off).roundToInt().coerceIn(1, w - 2)
                    val sy = (py + ny * off).roundToInt().coerceIn(1, h - 2)
                    val idx = sy * w + sx
                    val nearFrame = sx <= borderBand || sx >= w - 1 - borderBand ||
                        sy <= borderBand || sy >= h - 1 - borderBand
                    val m = if (nearFrame) max(mag[idx], rawMag[idx]) else mag[idx]
                    val useRaw = nearFrame && rawMag[idx] >= mag[idx]
                    val curGx = if (useRaw) rawGx[idx] else gx[idx]
                    val curGy = if (useRaw) rawGy[idx] else gy[idx]
                    if (m > 1f) {
                        val proj = abs(curGx * nx + curGy * ny)
                        val alignment = proj / m
                        if (alignment > 0.70f) {
                            val valScore = proj * alignment
                            if (valScore > bestAligned) bestAligned = valScore
                        }
                    }
                }
                val capped = (bestAligned / (edgeThreshold * 2.0f)).coerceIn(0f, 1.3f)
                alignedSum += capped
                if (bestAligned >= edgeThreshold * 0.55f) {
                    hitCount++
                    thirdHits[thirdIdx]++
                }

                // Adaptive inside (+4px, text-erased) vs outside (-4px clamped, raw near frame so thin dark desk stays dark)
                val ix = (px + nx * 4f).roundToInt().coerceIn(0, w - 1)
                val iy = (py + ny * 4f).roundToInt().coerceIn(0, h - 1)
                val ox = (px - nx * 4f).roundToInt().coerceIn(0, w - 1)
                val oy = (py - ny * 4f).roundToInt().coerceIn(0, h - 1)
                if (ox != px.roundToInt() || oy != py.roundToInt()) {
                    val iIdx = iy * w + ix
                    val oIdx = oy * w + ox
                    val outNearFrame = ox <= borderBand || ox >= w - 1 - borderBand ||
                        oy <= borderBand || oy >= h - 1 - borderBand
                    val outPaper = if (outNearFrame) rawPaperScore[oIdx] else paperScore[oIdx]
                    val outR = if (outNearFrame) rRawImg[oIdx] else rImg[oIdx]
                    val outG = if (outNearFrame) gRawImg[oIdx] else gImg[oIdx]
                    val outB = if (outNearFrame) bRawImg[oIdx] else bImg[oIdx]
                    val signedPaperDiff = paperScore[iIdx] - outPaper
                    val colorDiff = abs(rImg[iIdx] - outR) +
                        abs(gImg[iIdx] - outG) +
                        abs(bImg[iIdx] - outB)
                    // Signed polarity: reward inside > outside; penalize outside brighter than inside
                    val polarityScore = if (signedPaperDiff >= 8f) {
                        ((signedPaperDiff / 70f).coerceIn(0f, 1f) * 0.65f + (colorDiff / 160f).coerceIn(0f, 1f) * 0.35f)
                    } else if (signedPaperDiff > -8f) {
                        (colorDiff / 220f).coerceIn(0f, 0.35f)
                    } else {
                        0f
                    }
                    contrastSum += polarityScore
                    contrastSamples++
                }

                // Outside-is-Paper Rejection: probe 4px, 9px, 15px outside the edge
                // Uses rawPaperScore near image frame (preserves thin dark desk) and closed paperScore inside (catches text-filled white paper)
                for (dist in intArrayOf(4, 9, 15)) {
                    val ex = (px - nx * dist).roundToInt()
                    val ey = (py - ny * dist).roundToInt()
                    if (ex in 0 until w && ey in 0 until h) {
                        outsidePaperChecks++
                        val eIdx = ey * w + ex
                        val eNearFrame = ex <= borderBand || ex >= w - 1 - borderBand ||
                            ey <= borderBand || ey >= h - 1 - borderBand
                        val ePaper = if (eNearFrame) rawPaperScore[eIdx] else paperScore[eIdx]
                        val eR = if (eNearFrame) rRawImg[eIdx] else rImg[eIdx]
                        val eG = if (eNearFrame) gRawImg[eIdx] else gImg[eIdx]
                        val eB = if (eNearFrame) bRawImg[eIdx] else bImg[eIdx]
                        val cDist = abs(eR - model.paperR) +
                            abs(eG - model.paperG) +
                            abs(eB - model.paperB)
                        if (ePaper >= paperLikeMinScore && cDist < 60f) {
                            outsidePaperHits++
                        }
                    }
                }
            }

            // If > 45% of exterior band is still white paper, this edge is an interior text/header/table line!
            if (outsidePaperChecks >= 10) {
                val outPaperRatio = outsidePaperHits.toFloat() / outsidePaperChecks
                if (outPaperRatio > 0.45f) {
                    outsidePaperPenaltyAcc *= (1f - (outPaperRatio - 0.35f) * 1.35f).coerceIn(0.12f, 1f)
                }
            }

            val meanStrength = alignedSum / samplesPerSide
            val coverage = hitCount.toFloat() / samplesPerSide
            val t0 = thirdHits[0].toFloat() / max(1, thirdCounts[0])
            val t1 = thirdHits[1].toFloat() / max(1, thirdCounts[1])
            val t2 = thirdHits[2].toFloat() / max(1, thirdCounts[2])
            val minThird = min(t0, min(t1, t2))
            val balancedCov = minThird * 0.50f + t1 * 0.20f + coverage * 0.30f
            val rawSide = meanStrength * 0.38f + balancedCov * 0.62f
            sideScores[s] = rawSide
            realSideCount++
            if (contrastSamples > 0) {
                totalContrastBonus += contrastSum / contrastSamples
            }
        }

        if (realSideCount < 2) return 0f
        val minSide = sideScores.minOrNull() ?: 0f
        if (minSide < 0.14f) return 0f

        val avgSide = sideScores.average().toFloat()
        val geoMean = (sideScores[0] * sideScores[1] * sideScores[2] * sideScores[3]).toDouble().pow(0.25).toFloat()
        val edgeScore = avgSide * 0.45f + geoMean * 0.40f + minSide * 0.15f
        val contrastScore = (totalContrastBonus / 4f).coerceIn(0f, 1f)

        var angleDevSum = 0.0
        for (i in 0 until 4) {
            val prev = pts[(i + 3) % 4]
            val curr = pts[i]
            val next = pts[(i + 1) % 4]
            val v1x = prev.first - curr.first
            val v1y = prev.second - curr.second
            val v2x = next.first - curr.first
            val v2y = next.second - curr.second
            val denom = hypot(v1x.toDouble(), v1y.toDouble()) * hypot(v2x.toDouble(), v2y.toDouble())
            val cosA = ((v1x * v2x + v1y * v2y) / denom).coerceIn(-1.0, 1.0)
            val angleDeg = acos(cosA) * 180.0 / PI
            angleDevSum += abs(angleDeg - 90.0)
        }
        val avgAngleDev = (angleDevSum / 4.0).toFloat()
        val angleFactor = (1f - (avgAngleDev / 60f) * 0.25f).coerceIn(0.70f, 1.05f)

        val area = ordered.area()
        val areaFactor = area.toDouble().pow(0.26).toFloat().coerceIn(0.55f, 1.02f)

        val interiorPaperBonus = sampleInteriorPaperQuality(ordered, lumaImg, paperScore, w, h)

        val borderCount = Integer.bitCount(effectiveBorderMask)
        val borderPenalty = when (borderCount) {
            0 -> 1.0f
            1 -> 0.94f
            2 -> 0.86f
            else -> 0.40f
        }

        val floodBonus = if (fromFloodFill) 1.06f else 1.0f

        return (edgeScore * 0.56f + contrastScore * 0.32f + interiorPaperBonus * 0.12f) *
            areaFactor * angleFactor * borderPenalty * outsidePaperPenaltyAcc * floodBonus
    }

    private fun isEdgeFlushWithFrame(a: Pair<Float, Float>, b: Pair<Float, Float>, w: Int, h: Int): Boolean {
        val margin = 1.6f
        val nearLeft = a.first <= margin && b.first <= margin
        val nearRight = a.first >= w - 1 - margin && b.first >= w - 1 - margin
        val nearTop = a.second <= margin && b.second <= margin
        val nearBottom = a.second >= h - 1 - margin && b.second >= h - 1 - margin
        return nearLeft || nearRight || nearTop || nearBottom
    }

    private fun sampleInteriorPaperQuality(
        quad: DocumentQuad,
        lumaImg: FloatArray,
        paperScore: FloatArray,
        w: Int,
        h: Int
    ): Float {
        var sumPaper = 0f
        var sumLuma = 0f
        var count = 0
        for (iy in 1..5) {
            val v = iy / 6f
            for (ix in 1..5) {
                val u = ix / 6f
                val topX = quad.topLeft.x * (1f - u) + quad.topRight.x * u
                val topY = quad.topLeft.y * (1f - u) + quad.topRight.y * u
                val botX = quad.bottomLeft.x * (1f - u) + quad.bottomRight.x * u
                val botY = quad.bottomLeft.y * (1f - u) + quad.bottomRight.y * u
                val px = ((topX * (1f - v) + botX * v) * w).roundToInt().coerceIn(0, w - 1)
                val py = ((topY * (1f - v) + botY * v) * h).roundToInt().coerceIn(0, h - 1)
                val idx = py * w + px
                sumPaper += paperScore[idx]
                sumLuma += lumaImg[idx]
                count++
            }
        }
        if (count == 0) return 0.5f
        val meanLuma = sumLuma / count
        val meanPaper = sumPaper / count
        return ((meanLuma / 220f) * 0.5f + (meanPaper / 210f) * 0.5f).coerceIn(0f, 1f)
    }

    private fun intersectLines(l1: HoughLine, l2: HoughLine): Pair<Double, Double>? {
        val det = l1.cosT * l2.sinT - l2.cosT * l1.sinT
        if (abs(det) < 0.25) return null
        val x = (l2.sinT * l1.rho - l1.sinT * l2.rho) / det
        val y = (-l2.cosT * l1.rho + l1.cosT * l2.rho) / det
        return x to y
    }

    private fun inBounds(p: Pair<Double, Double>, w: Int, h: Int, padX: Double, padY: Double): Boolean {
        return p.first >= -padX && p.first <= w + padX && p.second >= -padY && p.second <= h + padY
    }

    private fun angularDiff180(a: Int, b: Int): Int {
        val d = abs(((a - b) % 180 + 180) % 180)
        return min(d, 180 - d)
    }

    private fun ceilDiag(w: Int, h: Int): Int {
        return hypot(w.toDouble(), h.toDouble()).toInt() + 2
    }
}
