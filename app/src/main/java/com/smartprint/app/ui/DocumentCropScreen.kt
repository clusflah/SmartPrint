package com.smartprint.app.ui

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.FitScreen
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.smartprint.app.model.DocumentQuad
import com.smartprint.app.model.NormalizedPoint
import com.smartprint.app.model.ScannedPage
import com.smartprint.app.scanner.DetectionEngine
import com.smartprint.app.scanner.DocumentRectifier
import com.smartprint.app.scanner.HybridDocumentDetector
import com.smartprint.app.scanner.ScanDocumentExporter
import com.smartprint.app.ui.theme.BrandIndigo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

private enum class DragTarget {
    NONE,
    CORNER_TL,
    CORNER_TR,
    CORNER_BR,
    CORNER_BL,
    EDGE_TOP,
    EDGE_RIGHT,
    EDGE_BOTTOM,
    EDGE_LEFT
}

/**
 * Interactive 4-corner perspective crop & straightening editor with edge-midpoint handles,
 * upright rotation display matching [page.rotationDeg], reversible quad coordinate mapping,
 * hybrid AI (DocAligner ONNX) + CV fallback detection, and a live zoom magnifying loupe.
 */
@Composable
fun DocumentCropScreen(
    page: ScannedPage,
    isEnglish: Boolean,
    isApplying: Boolean,
    snackbarHostState: SnackbarHostState,
    onCancel: () -> Unit,
    onApply: (DocumentQuad?) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val displayRot = ((page.rotationDeg % 360) + 360) % 360

    BackHandler(enabled = !isApplying) { onCancel() }

    var originalBmp by remember(page.originalFile.absolutePath) { mutableStateOf<Bitmap?>(null) }
    var displayBmp by remember(page.originalFile.absolutePath, displayRot) { mutableStateOf<Bitmap?>(null) }
    var isDetecting by remember { mutableStateOf(false) }

    // Edited in rotated display coordinates; mapped back to originalFile coords onApply
    var quad by remember(page.id, displayRot) {
        val baseOrig = page.cropQuad ?: page.autoDetectedQuad ?: DocumentQuad.FULL_PAGE
        mutableStateOf(DocumentRectifier.rotateQuad(baseOrig, displayRot))
    }

    DisposableEffect(page.originalFile.absolutePath, displayRot) {
        var loadedOrig: Bitmap? = null
        var loadedDisp: Bitmap? = null
        val job = scope.launch {
            val (orig, disp) = withContext(Dispatchers.IO) {
                val upright = ScanDocumentExporter.decodeUprightScaled(page.originalFile, maxDim = 1600)
                val rotated = if (upright != null && displayRot != 0) {
                    val m = Matrix().apply { postRotate(displayRot.toFloat()) }
                    Bitmap.createBitmap(upright, 0, 0, upright.width, upright.height, m, true)
                } else {
                    upright
                }
                upright to rotated
            }
            loadedOrig = orig
            loadedDisp = disp
            originalBmp = orig
            displayBmp = disp

            if (orig != null && page.cropQuad == null && page.autoDetectedQuad == null) {
                isDetecting = true
                val detection = withContext(Dispatchers.Default) {
                    HybridDocumentDetector.detectDocumentQuad(context, orig)
                }
                isDetecting = false
                if (detection.quad != null) {
                    quad = DocumentRectifier.rotateQuad(detection.quad, displayRot)
                }
            }
        }
        onDispose {
            job.cancel()
            if (loadedDisp != null && loadedDisp !== loadedOrig && !loadedDisp!!.isRecycled) {
                loadedDisp!!.recycle()
            }
            if (loadedOrig != null && !loadedOrig!!.isRecycled) {
                loadedOrig!!.recycle()
            }
        }
    }

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var dragTarget by remember { mutableStateOf(DragTarget.NONE) }
    var loupePoint by remember { mutableStateOf<NormalizedPoint?>(null) }
    var activeHandleIndex by remember { mutableIntStateOf(-1) }

    val imageRect = remember(displayBmp, canvasSize) {
        val bmp = displayBmp
        if (bmp == null || canvasSize.width <= 0 || canvasSize.height <= 0) {
            Rect.Zero
        } else {
            val pad = with(density) { 26.dp.toPx() }
            val availW = (canvasSize.width - pad * 2).coerceAtLeast(1f)
            val availH = (canvasSize.height - pad * 2).coerceAtLeast(1f)
            val scale = min(availW / bmp.width, availH / bmp.height)
            val drawW = bmp.width * scale
            val drawH = bmp.height * scale
            val left = (canvasSize.width - drawW) / 2f
            val top = (canvasSize.height - drawH) / 2f
            Rect(left, top, left + drawW, top + drawH)
        }
    }

    fun toCanvas(pt: NormalizedPoint): Offset = Offset(
        x = imageRect.left + pt.x * imageRect.width,
        y = imageRect.top + pt.y * imageRect.height
    )

    fun toNormalized(pos: Offset): NormalizedPoint = NormalizedPoint(
        x = ((pos.x - imageRect.left) / imageRect.width.coerceAtLeast(1f)).coerceIn(0f, 1f),
        y = ((pos.y - imageRect.top) / imageRect.height.coerceAtLeast(1f)).coerceIn(0f, 1f)
    )

    fun isEditableQuadValid(candidate: DocumentQuad): Boolean {
        return candidate.isConvex() && candidate.area() >= 0.04f
    }

    val cornerHitPx = with(density) { 42.dp.toPx() }
    val edgeHitPx = with(density) { 30.dp.toPx() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B1120))
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .background(Color(0xFF0F172A))
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onCancel, enabled = !isApplying) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isEnglish) "Crop & Perspective Fix" else "文档矫正与裁剪",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (isEnglish) "Drag corners or edges to align page borders"
                        else "拖动四角或边线中点微调，确认后自动拉直为方正页面",
                        color = Color(0xFF94A3B8),
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }

            // Interactive Crop Canvas
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .onSizeChanged { canvasSize = it },
                contentAlignment = Alignment.Center
            ) {
                val bmp = displayBmp
                if (bmp != null && !bmp.isRecycled && imageRect.width > 1f) {
                    val imgBitmap = remember(bmp) { bmp.asImageBitmap() }

                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(imageRect) {
                                detectDragGestures(
                                    onDragStart = { start ->
                                        val tl = toCanvas(quad.topLeft)
                                        val tr = toCanvas(quad.topRight)
                                        val br = toCanvas(quad.bottomRight)
                                        val bl = toCanvas(quad.bottomLeft)
                                        val corners = listOf(
                                            DragTarget.CORNER_TL to tl,
                                            DragTarget.CORNER_TR to tr,
                                            DragTarget.CORNER_BR to br,
                                            DragTarget.CORNER_BL to bl
                                        )
                                        val closestCorner = corners
                                            .map { it.first to hypot((start.x - it.second.x).toDouble(), (start.y - it.second.y).toDouble()).toFloat() }
                                            .minByOrNull { it.second }

                                        if (closestCorner != null && closestCorner.second <= cornerHitPx) {
                                            dragTarget = closestCorner.first
                                            activeHandleIndex = when (dragTarget) {
                                                DragTarget.CORNER_TL -> 0
                                                DragTarget.CORNER_TR -> 1
                                                DragTarget.CORNER_BR -> 2
                                                DragTarget.CORNER_BL -> 3
                                                else -> -1
                                            }
                                            loupePoint = when (dragTarget) {
                                                DragTarget.CORNER_TL -> quad.topLeft
                                                DragTarget.CORNER_TR -> quad.topRight
                                                DragTarget.CORNER_BR -> quad.bottomRight
                                                DragTarget.CORNER_BL -> quad.bottomLeft
                                                else -> null
                                            }
                                        } else {
                                            val midTop = Offset((tl.x + tr.x) / 2f, (tl.y + tr.y) / 2f)
                                            val midRight = Offset((tr.x + br.x) / 2f, (tr.y + br.y) / 2f)
                                            val midBottom = Offset((br.x + bl.x) / 2f, (br.y + bl.y) / 2f)
                                            val midLeft = Offset((bl.x + tl.x) / 2f, (bl.y + tl.y) / 2f)
                                            val edges = listOf(
                                                DragTarget.EDGE_TOP to midTop,
                                                DragTarget.EDGE_RIGHT to midRight,
                                                DragTarget.EDGE_BOTTOM to midBottom,
                                                DragTarget.EDGE_LEFT to midLeft
                                            )
                                            val closestEdge = edges
                                                .map { it.first to hypot((start.x - it.second.x).toDouble(), (start.y - it.second.y).toDouble()).toFloat() }
                                                .minByOrNull { it.second }

                                            if (closestEdge != null && closestEdge.second <= edgeHitPx) {
                                                dragTarget = closestEdge.first
                                                activeHandleIndex = -1
                                                loupePoint = toNormalized(start)
                                            } else {
                                                dragTarget = DragTarget.NONE
                                                activeHandleIndex = -1
                                                loupePoint = null
                                            }
                                        }
                                    },
                                    onDragEnd = {
                                        dragTarget = DragTarget.NONE
                                        activeHandleIndex = -1
                                        loupePoint = null
                                    },
                                    onDragCancel = {
                                        dragTarget = DragTarget.NONE
                                        activeHandleIndex = -1
                                        loupePoint = null
                                    },
                                    onDrag = { change, dragAmount ->
                                        if (dragTarget == DragTarget.NONE) return@detectDragGestures
                                        change.consume()
                                        val dx = dragAmount.x / imageRect.width.coerceAtLeast(1f)
                                        val dy = dragAmount.y / imageRect.height.coerceAtLeast(1f)

                                        val candidate = when (dragTarget) {
                                            DragTarget.CORNER_TL -> {
                                                val p = NormalizedPoint(quad.topLeft.x + dx, quad.topLeft.y + dy).clamped()
                                                quad.copy(topLeft = p)
                                            }
                                            DragTarget.CORNER_TR -> {
                                                val p = NormalizedPoint(quad.topRight.x + dx, quad.topRight.y + dy).clamped()
                                                quad.copy(topRight = p)
                                            }
                                            DragTarget.CORNER_BR -> {
                                                val p = NormalizedPoint(quad.bottomRight.x + dx, quad.bottomRight.y + dy).clamped()
                                                quad.copy(bottomRight = p)
                                            }
                                            DragTarget.CORNER_BL -> {
                                                val p = NormalizedPoint(quad.bottomLeft.x + dx, quad.bottomLeft.y + dy).clamped()
                                                quad.copy(bottomLeft = p)
                                            }
                                            DragTarget.EDGE_TOP -> quad.copy(
                                                topLeft = NormalizedPoint(quad.topLeft.x, quad.topLeft.y + dy).clamped(),
                                                topRight = NormalizedPoint(quad.topRight.x, quad.topRight.y + dy).clamped()
                                            )
                                            DragTarget.EDGE_BOTTOM -> quad.copy(
                                                bottomLeft = NormalizedPoint(quad.bottomLeft.x, quad.bottomLeft.y + dy).clamped(),
                                                bottomRight = NormalizedPoint(quad.bottomRight.x, quad.bottomRight.y + dy).clamped()
                                            )
                                            DragTarget.EDGE_LEFT -> quad.copy(
                                                topLeft = NormalizedPoint(quad.topLeft.x + dx, quad.topLeft.y).clamped(),
                                                bottomLeft = NormalizedPoint(quad.bottomLeft.x + dx, quad.bottomLeft.y).clamped()
                                            )
                                            DragTarget.EDGE_RIGHT -> quad.copy(
                                                topRight = NormalizedPoint(quad.topRight.x + dx, quad.topRight.y).clamped(),
                                                bottomRight = NormalizedPoint(quad.bottomRight.x + dx, quad.bottomRight.y).clamped()
                                            )
                                            DragTarget.NONE -> quad
                                        }

                                        if (isEditableQuadValid(candidate)) {
                                            quad = candidate
                                            loupePoint = when (dragTarget) {
                                                DragTarget.CORNER_TL -> candidate.topLeft
                                                DragTarget.CORNER_TR -> candidate.topRight
                                                DragTarget.CORNER_BR -> candidate.bottomRight
                                                DragTarget.CORNER_BL -> candidate.bottomLeft
                                                DragTarget.EDGE_TOP -> NormalizedPoint(
                                                    (candidate.topLeft.x + candidate.topRight.x) / 2f,
                                                    (candidate.topLeft.y + candidate.topRight.y) / 2f
                                                )
                                                DragTarget.EDGE_BOTTOM -> NormalizedPoint(
                                                    (candidate.bottomLeft.x + candidate.bottomRight.x) / 2f,
                                                    (candidate.bottomLeft.y + candidate.bottomRight.y) / 2f
                                                )
                                                DragTarget.EDGE_LEFT -> NormalizedPoint(
                                                    (candidate.topLeft.x + candidate.bottomLeft.x) / 2f,
                                                    (candidate.topLeft.y + candidate.bottomLeft.y) / 2f
                                                )
                                                DragTarget.EDGE_RIGHT -> NormalizedPoint(
                                                    (candidate.topRight.x + candidate.bottomRight.x) / 2f,
                                                    (candidate.topRight.y + candidate.bottomRight.y) / 2f
                                                )
                                                DragTarget.NONE -> null
                                            }
                                        }
                                    }
                                )
                            }
                    ) {
                        drawImage(
                            image = imgBitmap,
                            dstOffset = IntOffset(imageRect.left.roundToInt(), imageRect.top.roundToInt()),
                            dstSize = IntSize(imageRect.width.roundToInt(), imageRect.height.roundToInt())
                        )

                        val tl = toCanvas(quad.topLeft)
                        val tr = toCanvas(quad.topRight)
                        val br = toCanvas(quad.bottomRight)
                        val bl = toCanvas(quad.bottomLeft)

                        val scrimPath = Path().apply {
                            fillType = PathFillType.EvenOdd
                            addRect(imageRect)
                            moveTo(tl.x, tl.y)
                            lineTo(tr.x, tr.y)
                            lineTo(br.x, br.y)
                            lineTo(bl.x, bl.y)
                            close()
                        }
                        drawPath(scrimPath, color = Color.Black.copy(alpha = 0.54f))

                        val gridColor = Color(0x5538BDF8)
                        val gridStroke = 1.dp.toPx()
                        for (i in 1..2) {
                            val f = i / 3f
                            val leftPt = Offset(tl.x + (bl.x - tl.x) * f, tl.y + (bl.y - tl.y) * f)
                            val rightPt = Offset(tr.x + (br.x - tr.x) * f, tr.y + (br.y - tr.y) * f)
                            drawLine(gridColor, leftPt, rightPt, strokeWidth = gridStroke)

                            val topPt = Offset(tl.x + (tr.x - tl.x) * f, tl.y + (tr.y - tl.y) * f)
                            val botPt = Offset(bl.x + (br.x - bl.x) * f, bl.y + (br.y - bl.y) * f)
                            drawLine(gridColor, topPt, botPt, strokeWidth = gridStroke)
                        }

                        val borderPath = Path().apply {
                            moveTo(tl.x, tl.y)
                            lineTo(tr.x, tr.y)
                            lineTo(br.x, br.y)
                            lineTo(bl.x, bl.y)
                            close()
                        }
                        val accentColor = Color(0xFF38BDF8)
                        drawPath(borderPath, color = accentColor, style = Stroke(width = 2.5.dp.toPx()))

                        val edgeMidpoints = listOf(
                            Triple(tl, tr, DragTarget.EDGE_TOP),
                            Triple(tr, br, DragTarget.EDGE_RIGHT),
                            Triple(br, bl, DragTarget.EDGE_BOTTOM),
                            Triple(bl, tl, DragTarget.EDGE_LEFT)
                        )
                        val barHalfLen = 10.dp.toPx()
                        edgeMidpoints.forEach { (a, b, target) ->
                            val mid = Offset((a.x + b.x) / 2f, (a.y + b.y) / 2f)
                            val vx = b.x - a.x
                            val vy = b.y - a.y
                            val vLen = hypot(vx.toDouble(), vy.toDouble()).toFloat().coerceAtLeast(1f)
                            val ux = vx / vLen
                            val uy = vy / vLen
                            val isActive = dragTarget == target
                            drawLine(
                                color = Color.White,
                                start = Offset(mid.x - ux * barHalfLen, mid.y - uy * barHalfLen),
                                end = Offset(mid.x + ux * barHalfLen, mid.y + uy * barHalfLen),
                                strokeWidth = if (isActive) 6.dp.toPx() else 4.5.dp.toPx(),
                                cap = StrokeCap.Round
                            )
                            drawLine(
                                color = accentColor,
                                start = Offset(mid.x - ux * (barHalfLen * 0.7f), mid.y - uy * (barHalfLen * 0.7f)),
                                end = Offset(mid.x + ux * (barHalfLen * 0.7f), mid.y + uy * (barHalfLen * 0.7f)),
                                strokeWidth = 2.dp.toPx(),
                                cap = StrokeCap.Round
                            )
                        }

                        val cornerPts = listOf(tl, tr, br, bl)
                        cornerPts.forEachIndexed { idx, pt ->
                            val isActive = idx == activeHandleIndex
                            val outerR = if (isActive) 15.dp.toPx() else 12.dp.toPx()
                            val innerR = if (isActive) 11.dp.toPx() else 8.5.dp.toPx()
                            drawCircle(color = accentColor.copy(alpha = 0.28f), radius = outerR + 5.dp.toPx(), center = pt)
                            drawCircle(color = Color.White, radius = outerR, center = pt)
                            drawCircle(color = accentColor, radius = innerR, center = pt)
                            drawCircle(color = Color.White, radius = 3.5.dp.toPx(), center = pt)
                        }
                    }

                    val activeLoupe = loupePoint
                    if (activeLoupe != null) {
                        val placeOnRight = activeLoupe.x < 0.5f
                        Box(
                            modifier = Modifier
                                .align(if (placeOnRight) Alignment.TopEnd else Alignment.TopStart)
                                .padding(14.dp)
                                .size(112.dp)
                                .clip(CircleShape)
                                .border(2.5.dp, Color(0xFF38BDF8), CircleShape)
                                .background(Color.Black)
                        ) {
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val srcHalfW = (bmp.width * 0.085f).roundToInt().coerceAtLeast(24)
                                val srcHalfH = srcHalfW
                                val cx = (activeLoupe.x * bmp.width).roundToInt().coerceIn(0, bmp.width - 1)
                                val cy = (activeLoupe.y * bmp.height).roundToInt().coerceIn(0, bmp.height - 1)
                                val left = (cx - srcHalfW).coerceIn(0, (bmp.width - 2).coerceAtLeast(0))
                                val top = (cy - srcHalfH).coerceIn(0, (bmp.height - 2).coerceAtLeast(0))
                                val right = (cx + srcHalfW).coerceIn(left + 1, bmp.width)
                                val bottom = (cy + srcHalfH).coerceIn(top + 1, bmp.height)

                                drawImage(
                                    image = imgBitmap,
                                    srcOffset = IntOffset(left, top),
                                    srcSize = IntSize(right - left, bottom - top),
                                    dstOffset = IntOffset.Zero,
                                    dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt())
                                )
                                val crossX = ((cx - left).toFloat() / (right - left).coerceAtLeast(1)) * size.width
                                val crossY = ((cy - top).toFloat() / (bottom - top).coerceAtLeast(1)) * size.height
                                val cColor = Color(0xFF38BDF8)
                                drawLine(cColor, Offset(crossX - 18f, crossY), Offset(crossX + 18f, crossY), strokeWidth = 2.5f)
                                drawLine(cColor, Offset(crossX, crossY - 18f), Offset(crossX, crossY + 18f), strokeWidth = 2.5f)
                                drawCircle(Color.White, radius = 3.5f, center = Offset(crossX, crossY))
                            }
                        }
                    }
                } else {
                    CircularProgressIndicator(color = Color(0xFF38BDF8))
                }

                if (isDetecting || isApplying) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color.Black.copy(alpha = 0.72f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(
                                color = Color(0xFF38BDF8),
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                            Text(
                                text = if (isApplying) {
                                    if (isEnglish) "Rectifying document..." else "正在透视矫正裁剪..."
                                } else {
                                    if (isEnglish) "Detecting page edges..." else "正在 AI 智能识别文档边缘..."
                                },
                                color = Color.White,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }

            // Bottom Action Controls
            Surface(
                color = Color(0xFF0F172A),
                tonalElevation = 4.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        TextButton(
                            enabled = !isApplying && !isDetecting && originalBmp != null,
                            onClick = {
                                val orig = originalBmp ?: return@TextButton
                                scope.launch {
                                    isDetecting = true
                                    val detection = withContext(Dispatchers.Default) {
                                        HybridDocumentDetector.detectDocumentQuad(context, orig)
                                    }
                                    isDetecting = false
                                    if (detection.quad != null) {
                                        quad = DocumentRectifier.rotateQuad(detection.quad, displayRot)
                                        val msg = when (detection.engine) {
                                            DetectionEngine.ENGINE_ONNX ->
                                                if (isEnglish) "AI detected page borders (${detection.inferenceMs}ms)"
                                                else "AI 已精准识别纸张边缘 (${detection.inferenceMs}ms)"
                                            DetectionEngine.ENGINE_CV_FALLBACK ->
                                                if (isEnglish) "Detected page borders (CV fallback)"
                                                else "已识别纸张边缘（传统视觉兜底）"
                                            DetectionEngine.NONE -> null
                                        }
                                        if (msg != null) {
                                            snackbarHostState.currentSnackbarData?.dismiss()
                                            snackbarHostState.showSnackbar(msg, duration = SnackbarDuration.Short)
                                        }
                                    } else {
                                        quad = DocumentQuad.defaultInset(0.02f)
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        snackbarHostState.showSnackbar(
                                            message = if (isEnglish) "Page already fills frame or low contrast — adjust corners if needed"
                                            else "页面已接近全画幅或背景对比度较低，已放置贴边参考框",
                                            duration = SnackbarDuration.Short
                                        )
                                    }
                                }
                            }
                        ) {
                            Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (isEnglish) "Auto Detect" else "自动识别边缘", color = Color(0xFF38BDF8))
                        }
                        TextButton(
                            enabled = !isApplying && !isDetecting,
                            onClick = { quad = DocumentQuad.FULL_PAGE }
                        ) {
                            Icon(Icons.Default.FitScreen, contentDescription = null, tint = Color(0xFFCBD5E1), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (isEnglish) "Full Image" else "恢复全图", color = Color(0xFFCBD5E1))
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = onCancel,
                            enabled = !isApplying,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(if (isEnglish) "Cancel" else "取消", color = Color(0xFFE2E8F0))
                        }
                        Button(
                            onClick = {
                                val origQuad = DocumentRectifier.unrotateQuad(quad, displayRot)
                                val resultQuad = origQuad.takeUnless { it.isFullPage(0.008f) }
                                onApply(resultQuad)
                            },
                            enabled = !isApplying && !isDetecting,
                            modifier = Modifier
                                .weight(1.4f)
                                .height(48.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = BrandIndigo)
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (isEnglish) "Apply Rectify" else "确认矫正裁剪",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 128.dp)
        )
    }
}
