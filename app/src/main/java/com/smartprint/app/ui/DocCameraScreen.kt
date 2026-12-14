package com.smartprint.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CropFree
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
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

/**
 * Full-screen USB UVC Document Camera (高拍仪) Live Viewfinder.
 * Supports live MJPEG preview, resolution switching, rotation, B&W enhancement,
 * single-shot capture, and 3-second timed continuous page shooting (定时连拍).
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
    var autoTimerEnabled by remember { mutableStateOf(false) }
    var countdownSec by remember { mutableIntStateOf(3) }
    var showDiagnostics by remember { mutableStateOf(false) }

    BackHandler {
        autoTimerEnabled = false
        onClose()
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E17))
    ) {
        // Live UVC Preview Surface
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 96.dp, bottom = 180.dp),
            contentAlignment = Alignment.Center
        ) {
            val bmp = uiState.docCameraPreviewBitmap
            val err = uiState.docCameraError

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
                            if (en) "Tip: Try switching to a lower resolution above or use a powered OTG hub."
                            else "提示：若部分手机 OTG 供电不足，可在上方切换较低分辨率或使用带供电口的 OTG 线。",
                            color = Color(0xFF94A3B8),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                bmp != null && !bmp.isRecycled -> {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "高拍仪实时画面",
                        modifier = Modifier
                            .fillMaxSize()
                            .rotate(uiState.docCameraRotationDeg.toFloat()),
                        contentScale = ContentScale.Fit
                    )
                    // Subtle A4 corner alignment guide overlay
                    A4GuideOverlay(modifier = Modifier.fillMaxSize().padding(24.dp))
                }

                else -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(horizontal = 24.dp)
                    ) {
                        CircularProgressIndicator(color = Color(0xFF60A5FA))
                        Text(
                            if (en) "Starting USB UVC camera stream..." else "正在启动高拍仪高清视频流...",
                            color = Color(0xFFCBD5E1),
                            style = MaterialTheme.typography.bodySmall
                        )
                        val diag = uiState.docCameraDiagnostics
                        if (!diag.isNullOrBlank()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Color.White.copy(alpha = 0.08f)
                            ) {
                                Text(
                                    text = diag,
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

            if (autoTimerEnabled && err == null) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = Color.Black.copy(alpha = 0.65f),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 12.dp)
                ) {
                    Text(
                        text = if (en) "Auto capture in ${countdownSec}s..." else "定时连拍中 · ${countdownSec} 秒后自动拍摄",
                        color = Color(0xFF38BDF8),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }

            val healthWarning = uiState.docCameraHealthWarning
            if (healthWarning != null && err == null) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xCC7C2D12),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(
                            top = if (autoTimerEnabled) 56.dp else 12.dp,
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

            val liveDiag = uiState.docCameraDiagnostics
            if (bmp != null && err == null && !liveDiag.isNullOrBlank() && (showDiagnostics || healthWarning != null)) {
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

        // Top Bar: Device Name, FPS, Resolution Picker
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 12.dp, vertical = 8.dp)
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
                    Text(
                        text = "${uiState.docCameraActiveFrame?.label ?: "-"} · ${uiState.docCameraFps} FPS",
                        color = if (showDiagnostics) Color(0xFF38BDF8) else Color(0xFF94A3B8),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.clickable { showDiagnostics = !showDiagnostics }
                    )
                }
                IconButton(onClick = onRotate) {
                    Icon(Icons.AutoMirrored.Filled.RotateRight, contentDescription = "Rotate", tint = Color.White)
                }
                IconButton(onClick = onToggleAutoCrop) {
                    Icon(
                        Icons.Default.CropFree,
                        contentDescription = if (en) "Auto Crop" else "自动矫正裁剪",
                        tint = if (uiState.scanSettings.autoCropAndDeskew) Color(0xFF38BDF8) else Color.White
                    )
                }
                IconButton(onClick = onToggleEnhance) {
                    Icon(
                        Icons.Default.AutoFixHigh,
                        contentDescription = "Enhance",
                        tint = if (uiState.scanSettings.enhanceDocument) Color(0xFF38BDF8) else Color.White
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

        // Bottom Controls: Auto-Timer | Big Shutter Button | Done (N pages)
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.72f))
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 18.dp),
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

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 120.dp)
        )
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
