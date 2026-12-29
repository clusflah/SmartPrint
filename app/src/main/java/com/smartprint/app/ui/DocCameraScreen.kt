package com.smartprint.app.ui

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smartprint.app.scanner.DiscoveredDocCamera
import com.smartprint.app.scanner.UvcDescriptorParser
import com.smartprint.app.ui.theme.BrandGreen
import com.smartprint.app.ui.theme.BrandIndigo
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen USB UVC Document Camera (高拍仪) Live Viewfinder.
 * Supports true immersive fullscreen mode, matrix-based full-bleed rotation,
 * resolution switching, auto-crop/enhance feedback, single-shot capture,
 * and 3-second timed continuous page shooting (定时连拍).
 */
@Composable
fun DocCameraScreen(
    uiState: PrintUiState,
    camera: DiscoveredDocCamera?,
    snackbarHostState: SnackbarHostState,
    onClose: () -> Unit,
    onSelectResolution: (UvcDescriptorParser.UvcFrameOption) -> Unit,
    onRotate: () -> Unit,
    onToggleAutoCrop: () -> Unit,
    onToggleEnhance: () -> Unit,
    onCapture: () -> Unit,
    onFinishToReview: () -> Unit
) {
    val en = uiState.isEnglish
    val scope = rememberCoroutineScope()
    var autoTimerEnabled by remember { mutableStateOf(false) }
    var countdownSec by remember { mutableIntStateOf(3) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var isFullscreen by remember { mutableStateOf(false) }
    var isFillMode by remember { mutableStateOf(false) }
    var showFullscreenControls by remember { mutableStateOf(true) }

    fun showFeedback(msg: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = msg,
                duration = SnackbarDuration.Short
            )
        }
    }

    BackHandler {
        if (isFullscreen) {
            isFullscreen = false
            showFullscreenControls = true
        } else {
            autoTimerEnabled = false
            onClose()
        }
    }

    // 3-second continuous book/homework page scanner timer
    LaunchedEffect(autoTimerEnabled, uiState.docCameraError) {
        if (!autoTimerEnabled || uiState.docCameraError != null) return@LaunchedEffect
        while (autoTimerEnabled) {
            for (s in 3 downTo 1) {
                countdownSec = s
                delay(1000L)
                if (!autoTimerEnabled) return@LaunchedEffect
            }
            onCapture()
            delay(500L)
        }
    }

    val bmp = uiState.docCameraPreviewBitmap
    val err = uiState.docCameraError
    val healthWarning = uiState.docCameraHealthWarning
    val liveDiag = uiState.docCameraDiagnostics
    val normalizedRot = ((uiState.docCameraRotationDeg % 360) + 360) % 360

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E17))
    ) {
        if (isFullscreen) {
            // ==================== True Immersive Fullscreen Preview ====================
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        showFullscreenControls = !showFullscreenControls
                    },
                contentAlignment = Alignment.Center
            ) {
                PreviewStageContent(
                    bmp = bmp,
                    err = err,
                    rotationDeg = normalizedRot,
                    fillMode = isFillMode,
                    isEnglish = en,
                    diagnostics = liveDiag,
                    showGuideOverlay = !isFillMode,
                    modifier = Modifier.fillMaxSize()
                )

                StatusOverlays(
                    autoTimerEnabled = autoTimerEnabled,
                    countdownSec = countdownSec,
                    healthWarning = healthWarning,
                    liveDiag = liveDiag,
                    hasBitmap = bmp != null,
                    hasError = err != null,
                    showDiagnostics = showDiagnostics,
                    isEnglish = en,
                    topOffsetDp = 64
                )
            }

            if (showFullscreenControls) {
                // Floating top-right controls: Fit/Fill toggle + Rotate + Exit Fullscreen
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = Color.Black.copy(alpha = 0.6f),
                        modifier = Modifier.clickable {
                            isFillMode = !isFillMode
                            showFeedback(
                                if (isFillMode) {
                                    if (en) "Fullscreen Fill mode" else "全屏填充模式（铺满屏幕）"
                                } else {
                                    if (en) "Fullscreen Fit mode" else "全屏适应模式（完整显示 A4）"
                                }
                            )
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                Icons.Default.AspectRatio,
                                contentDescription = null,
                                tint = if (isFillMode) Color(0xFF38BDF8) else Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = if (isFillMode) (if (en) "Fill" else "填充") else (if (en) "Fit" else "适应"),
                                color = Color.White,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }

                    Surface(
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.6f)
                    ) {
                        IconButton(
                            onClick = {
                                val nextDeg = (normalizedRot + 90) % 360
                                onRotate()
                                showFeedback(if (en) "Rotated to ${nextDeg}°" else "画面已旋转至 ${nextDeg}°（已自动记忆）")
                            }
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.RotateRight,
                                contentDescription = if (en) "Rotate" else "旋转画面",
                                tint = Color.White
                            )
                        }
                    }

                    Surface(
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.6f)
                    ) {
                        IconButton(
                            onClick = {
                                isFullscreen = false
                                showFullscreenControls = true
                            }
                        ) {
                            Icon(
                                Icons.Default.FullscreenExit,
                                contentDescription = if (en) "Exit Fullscreen" else "退出全屏",
                                tint = Color.White
                            )
                        }
                    }
                }

                // Floating bottom shutter bar in fullscreen
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.35f))
                            .border(BorderStroke(4.dp, Color.White), CircleShape)
                            .padding(6.dp)
                            .clip(CircleShape)
                            .background(Color.White)
                            .clickable { onCapture() }
                    )

                    if (uiState.scannedPages.isNotEmpty()) {
                        Button(
                            onClick = {
                                autoTimerEnabled = false
                                isFullscreen = false
                                onFinishToReview()
                            },
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = BrandGreen)
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = if (en) "Review (${uiState.scannedPages.size})" else "查看 (${uiState.scannedPages.size})",
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        } else {
            // ==================== Standard 3-Section Column Layout (Zero Overlap) ====================
            Column(modifier = Modifier.fillMaxSize()) {
                // 1. Top Bar: Device Name, FPS, Explicit Tool Buttons, Resolution Picker
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.65f))
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { autoTimerEnabled = false; onClose() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close", tint = Color.White)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = camera?.name ?: (if (en) "USB Document Camera" else "USB 高拍仪"),
                                color = Color.White,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                            val targetFrame = uiState.docCameraActiveFrame
                            val actualSize = uiState.docCameraActualSize
                            val resMismatch = actualSize != null && targetFrame != null &&
                                (actualSize.first != targetFrame.width || actualSize.second != targetFrame.height)
                            val resLabel = when {
                                actualSize != null && resMismatch ->
                                    if (en) "${actualSize.first}×${actualSize.second} (req ${targetFrame?.label})"
                                    else "实出 ${actualSize.first}×${actualSize.second} (请求 ${targetFrame?.label})"
                                actualSize != null -> "${actualSize.first}×${actualSize.second}"
                                else -> targetFrame?.label ?: "-"
                            }
                            Text(
                                text = "$resLabel · ${uiState.docCameraFps} FPS · ${normalizedRot}°",
                                color = when {
                                    resMismatch -> Color(0xFFFBBF24)
                                    showDiagnostics -> Color(0xFF38BDF8)
                                    else -> Color(0xFF94A3B8)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.clickable { showDiagnostics = !showDiagnostics }
                            )
                        }

                        // Rotate 90° CW (auto-persisted)
                        IconButton(
                            onClick = {
                                val nextDeg = (normalizedRot + 90) % 360
                                onRotate()
                                showFeedback(if (en) "Rotated to ${nextDeg}°" else "画面已旋转至 ${nextDeg}°（已自动记忆）")
                            }
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.RotateRight,
                                contentDescription = if (en) "Rotate" else "旋转画面",
                                tint = Color.White
                            )
                        }

                        // Auto Crop & Deskew (distinct Crop icon + explicit feedback)
                        IconButton(
                            onClick = {
                                val nextEnabled = !uiState.scanSettings.autoCropAndDeskew
                                onToggleAutoCrop()
                                showFeedback(
                                    if (nextEnabled) {
                                        if (en) "Auto crop & deskew enabled" else "已开启拍照自动裁剪矫正"
                                    } else {
                                        if (en) "Auto crop & deskew disabled" else "已关闭拍照自动裁剪矫正"
                                    }
                                )
                            }
                        ) {
                            Icon(
                                Icons.Default.Crop,
                                contentDescription = if (en) "Auto Crop" else "自动裁剪",
                                tint = if (uiState.scanSettings.autoCropAndDeskew) Color(0xFF38BDF8) else Color.White
                            )
                        }

                        // Document Enhancement (explicit feedback)
                        IconButton(
                            onClick = {
                                val nextEnabled = !uiState.scanSettings.enhanceDocument
                                onToggleEnhance()
                                showFeedback(
                                    if (nextEnabled) {
                                        if (en) "Document enhancement enabled" else "已开启去底灰文档增强"
                                    } else {
                                        if (en) "Document enhancement disabled" else "已关闭去底灰文档增强"
                                    }
                                )
                            }
                        ) {
                            Icon(
                                Icons.Default.AutoFixHigh,
                                contentDescription = if (en) "Enhance" else "文档增强",
                                tint = if (uiState.scanSettings.enhanceDocument) Color(0xFF38BDF8) else Color.White
                            )
                        }

                        // True Fullscreen Preview Toggle
                        IconButton(
                            onClick = {
                                isFullscreen = true
                                showFullscreenControls = true
                                showFeedback(if (en) "Tap preview to hide/show controls" else "已进入全屏预览，轻触画面可隐藏/呼出按钮")
                            }
                        ) {
                            Icon(
                                Icons.Default.Fullscreen,
                                contentDescription = if (en) "Fullscreen" else "全屏预览",
                                tint = Color.White
                            )
                        }
                    }

                    val resolutions = camera?.supportedResolutions.orEmpty().take(10)
                    if (resolutions.size > 1) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            resolutions.forEach { res ->
                                val selected = res == uiState.docCameraActiveFrame
                                FilterChip(
                                    selected = selected,
                                    onClick = { onSelectResolution(res) },
                                    label = { Text(res.label, color = if (selected) Color.White else Color(0xFFCBD5E1)) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = BrandIndigo,
                                        containerColor = Color.White.copy(alpha = 0.1f)
                                    )
                                )
                            }
                        }
                    }
                }

                // 2. Live UVC Preview Stage (dynamically fills remaining space — zero overlap!)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    PreviewStageContent(
                        bmp = bmp,
                        err = err,
                        rotationDeg = normalizedRot,
                        fillMode = false,
                        isEnglish = en,
                        diagnostics = liveDiag,
                        showGuideOverlay = true,
                        modifier = Modifier.fillMaxSize()
                    )

                    StatusOverlays(
                        autoTimerEnabled = autoTimerEnabled,
                        countdownSec = countdownSec,
                        healthWarning = healthWarning,
                        liveDiag = liveDiag,
                        hasBitmap = bmp != null,
                        hasError = err != null,
                        showDiagnostics = showDiagnostics,
                        isEnglish = en,
                        topOffsetDp = 8
                    )
                }

                // 3. Bottom Controls: Auto-Timer | Big Shutter Button | Done (N pages)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.72f))
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        // Auto Timer Continuous Scan Toggle
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { autoTimerEnabled = !autoTimerEnabled }
                                .padding(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(if (autoTimerEnabled) Color(0xFF0EA5E9) else Color.White.copy(alpha = 0.14f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.Timer, contentDescription = null, tint = Color.White)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = if (autoTimerEnabled) {
                                    if (en) "Stop Auto" else "停止连拍"
                                } else {
                                    if (en) "Auto 3s" else "3秒连拍"
                                },
                                color = if (autoTimerEnabled) Color(0xFF38BDF8) else Color(0xFFCBD5E1),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }

                        // Big Studio Shutter Button
                        Box(
                            modifier = Modifier
                                .size(76.dp)
                                .clip(CircleShape)
                                .border(BorderStroke(4.dp, Color.White), CircleShape)
                                .padding(6.dp)
                                .clip(CircleShape)
                                .background(Color.White)
                                .clickable { onCapture() }
                        )

                        // Finish & Review / OCR / Print Button
                        Button(
                            onClick = {
                                autoTimerEnabled = false
                                onFinishToReview()
                            },
                            enabled = uiState.scannedPages.isNotEmpty(),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = BrandGreen,
                                disabledContainerColor = Color.White.copy(alpha = 0.14f)
                            )
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = if (uiState.scannedPages.isEmpty()) {
                                    if (en) "Done" else "完成"
                                } else {
                                    if (en) "Review (${uiState.scannedPages.size})" else "查看 (${uiState.scannedPages.size})"
                                },
                                fontWeight = FontWeight.Bold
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
                .navigationBarsPadding()
                .padding(bottom = if (isFullscreen) 112.dp else 116.dp)
        )
    }
}

@Composable
private fun PreviewStageContent(
    bmp: Bitmap?,
    err: String?,
    rotationDeg: Int,
    fillMode: Boolean,
    isEnglish: Boolean,
    diagnostics: String?,
    showGuideOverlay: Boolean,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        when {
            err != null -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Icon(Icons.Default.VideocamOff, contentDescription = null, tint = Color(0xFFF87171), modifier = Modifier.size(48.dp))
                    Text(err, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        if (isEnglish) "Tip: Try switching to a lower resolution above or use a powered OTG hub."
                        else "提示：若部分手机 OTG 供电不足，可在上方切换较低分辨率或使用带供电口的 OTG 线。",
                        color = Color(0xFF94A3B8),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            bmp != null && !bmp.isRecycled -> {
                RotatedBitmapPreview(
                    bitmap = bmp,
                    rotationDeg = rotationDeg,
                    fillMode = fillMode,
                    modifier = Modifier.fillMaxSize()
                )
                if (showGuideOverlay) {
                    A4GuideOverlay(modifier = Modifier.fillMaxSize().padding(14.dp))
                }
            }

            else -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(horizontal = 24.dp)
                ) {
                    CircularProgressIndicator(color = Color(0xFF60A5FA))
                    Text(
                        if (isEnglish) "Starting USB UVC camera stream..." else "正在启动高拍仪高清视频流...",
                        color = Color(0xFFCBD5E1),
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (!diagnostics.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Color.White.copy(alpha = 0.08f)
                        ) {
                            Text(
                                text = diagnostics,
                                color = Color(0xFF94A3B8),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Draws [bitmap] rotated clockwise by [rotationDeg] (0/90/180/270) using a Canvas Matrix,
 * scaling against the post-rotation dimensions so 90°/270° portrait A4 previews fill the
 * entire viewfinder without Compose's post-layout .rotate() shrinking bug.
 */
@Composable
private fun RotatedBitmapPreview(
    bitmap: Bitmap,
    rotationDeg: Int,
    fillMode: Boolean,
    modifier: Modifier = Modifier
) {
    val drawMatrix = remember { Matrix() }
    val drawPaint = remember { Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG) }

    Canvas(modifier = modifier) {
        if (bitmap.isRecycled) return@Canvas
        val canvasW = size.width
        val canvasH = size.height
        val bmpW = bitmap.width.toFloat()
        val bmpH = bitmap.height.toFloat()
        if (canvasW <= 0f || canvasH <= 0f || bmpW <= 0f || bmpH <= 0f) return@Canvas

        val rot = ((rotationDeg % 360) + 360) % 360
        val swapped = (rot == 90 || rot == 270)
        val effectiveW = if (swapped) bmpH else bmpW
        val effectiveH = if (swapped) bmpW else bmpH

        val scale = if (fillMode) {
            max(canvasW / effectiveW, canvasH / effectiveH)
        } else {
            min(canvasW / effectiveW, canvasH / effectiveH)
        }

        drawMatrix.reset()
        drawMatrix.postTranslate(-bmpW / 2f, -bmpH / 2f)
        if (rot != 0) {
            drawMatrix.postRotate(rot.toFloat())
        }
        drawMatrix.postScale(scale, scale)
        drawMatrix.postTranslate(canvasW / 2f, canvasH / 2f)

        clipRect {
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawBitmap(bitmap, drawMatrix, drawPaint)
            }
        }
    }
}

@Composable
private fun BoxScope.StatusOverlays(
    autoTimerEnabled: Boolean,
    countdownSec: Int,
    healthWarning: String?,
    liveDiag: String?,
    hasBitmap: Boolean,
    hasError: Boolean,
    showDiagnostics: Boolean,
    isEnglish: Boolean,
    topOffsetDp: Int
) {
    if (autoTimerEnabled && !hasError) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = Color.Black.copy(alpha = 0.65f),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = topOffsetDp.dp)
        ) {
            Text(
                text = if (isEnglish) "Auto capture in ${countdownSec}s..." else "定时连拍中 · ${countdownSec} 秒后自动拍摄",
                color = Color(0xFF38BDF8),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }
    }

    if (healthWarning != null && !hasError) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color(0xCC7C2D12),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(
                    top = (if (autoTimerEnabled) topOffsetDp + 44 else topOffsetDp).dp,
                    start = 16.dp,
                    end = 16.dp
                )
        ) {
            Text(
                text = healthWarning,
                color = Color(0xFFFED7AA),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
            )
        }
    }

    if (hasBitmap && !hasError && !liveDiag.isNullOrBlank() && (showDiagnostics || healthWarning != null)) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = Color.Black.copy(alpha = 0.72f),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Text(
                text = liveDiag,
                color = Color(0xFFCBD5E1),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }
    }
}

@Composable
private fun A4GuideOverlay(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = 3.dp.toPx()
        val cornerLen = 28.dp.toPx()
        val color = Color(0xAA38BDF8)
        val w = size.width
        val h = size.height

        // Top-Left
        drawLine(color, Offset(0f, 0f), Offset(cornerLen, 0f), stroke)
        drawLine(color, Offset(0f, 0f), Offset(0f, cornerLen), stroke)
        // Top-Right
        drawLine(color, Offset(w, 0f), Offset(w - cornerLen, 0f), stroke)
        drawLine(color, Offset(w, 0f), Offset(w, cornerLen), stroke)
        // Bottom-Left
        drawLine(color, Offset(0f, h), Offset(cornerLen, h), stroke)
        drawLine(color, Offset(0f, h), Offset(0f, h - cornerLen), stroke)
        // Bottom-Right
        drawLine(color, Offset(w, h), Offset(w - cornerLen, h), stroke)
        drawLine(color, Offset(w, h), Offset(w, h - cornerLen), stroke)
    }
}
