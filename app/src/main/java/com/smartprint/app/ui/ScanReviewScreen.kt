package com.smartprint.app.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.smartprint.app.model.ScanOutputFormat
import com.smartprint.app.scanner.ScanDocumentExporter
import com.smartprint.app.ui.theme.BrandIndigo

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScanReviewScreen(
    uiState: PrintUiState,
    hasHardwareScanner: Boolean,
    hasDocCamera: Boolean,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onSelectPage: (Int) -> Unit,
    onCropPage: () -> Unit,
    onRotatePage: () -> Unit,
    onToggleEnhance: () -> Unit,
    onDeletePage: () -> Unit,
    onAddCameraPage: () -> Unit,
    onAddDocCameraPage: () -> Unit,
    onAddHardwareScanPage: () -> Unit,
    onRunOcr: () -> Unit,
    onSelectFormat: (ScanOutputFormat) -> Unit,
    onSaveToDevice: () -> Unit,
    onShare: () -> Unit,
    onPrintDirectly: () -> Unit
) {
    val en = uiState.isEnglish
    val pages = uiState.scannedPages
    val activeIdx = uiState.activeScanPageIndex.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
    val activePage = pages.getOrNull(activeIdx)

    BackHandler(enabled = !uiState.isExportingScan && !uiState.isScanningDocument && !uiState.isProcessingScanPage) {
        onBack()
    }

    var previewBmp by remember(activePage?.displayFile?.absolutePath, activePage?.displayFile?.lastModified()) {
        mutableStateOf<Bitmap?>(null)
    }

    DisposableEffect(activePage?.displayFile?.absolutePath, activePage?.displayFile?.lastModified()) {
        val file = activePage?.displayFile
        val decoded = if (file != null && file.exists()) {
            runCatching {
                ScanDocumentExporter.decodeUprightScaled(file, maxDim = 1400)
            }.getOrNull()
        } else null
        previewBmp = decoded
        onDispose {
            decoded?.recycle()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                title = {
                    Column {
                        Text(
                            text = if (en) "Scanned Document" else "扫描文档预览",
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (en) "${pages.size} page(s) ready" else "共 ${pages.size} 页 · 可继续加页、导出或直接打印",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onShare, enabled = !uiState.isExportingScan) {
                        Icon(Icons.Default.Share, contentDescription = "Share")
                    }
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 4.dp, shadowElevation = 8.dp) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (uiState.isExportingScan || uiState.isScanningDocument || uiState.isRunningOcr || uiState.isProcessingScanPage) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        val statusText = when {
                            uiState.ocrProgressText.isNotBlank() -> uiState.ocrProgressText
                            uiState.isProcessingScanPage -> if (en) "Rectifying & processing page..." else "正在自动矫正与优化页面..."
                            else -> ""
                        }
                        if (statusText.isNotBlank()) {
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = onSaveToDevice,
                            enabled = !uiState.isExportingScan && pages.isNotEmpty(),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (en) "Save ${uiState.scanSettings.outputFormat.label}"
                                else "保存 ${uiState.scanSettings.outputFormat.label}"
                            )
                        }
                        Button(
                            onClick = onPrintDirectly,
                            enabled = !uiState.isExportingScan && pages.isNotEmpty(),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = BrandIndigo)
                        ) {
                            Icon(Icons.Default.Print, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (en) "Print / Copy" else "打印 / 复印",
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Document Page Preview Area
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                val bmp = previewBmp
                if (bmp != null && !bmp.isRecycled) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(14.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.White),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    CircularProgressIndicator()
                }
            }

            // Page Pager Row
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                IconButton(onClick = { onSelectPage(activeIdx - 1) }, enabled = activeIdx > 0) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Prev")
                }
                Text(
                    text = if (en) "Page ${activeIdx + 1} / ${pages.size}" else "第 ${activeIdx + 1} / ${pages.size} 页",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                IconButton(onClick = { onSelectPage(activeIdx + 1) }, enabled = activeIdx < pages.lastIndex) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Next")
                }
            }

            // Edit Toolbar: Crop/Deskew, OCR, Rotate, Enhance, Add Page, Delete
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
            ) {
                ScanToolAction(
                    icon = Icons.Default.Crop,
                    label = if (en) "Crop" else "矫正裁剪",
                    highlighted = activePage?.cropQuad != null,
                    onClick = onCropPage
                )
                ScanToolAction(
                    icon = Icons.Default.TextFields,
                    label = if (en) "OCR" else "OCR 识字",
                    highlighted = uiState.ocrResults.isNotEmpty(),
                    onClick = onRunOcr
                )
                ScanToolAction(
                    icon = Icons.AutoMirrored.Filled.RotateRight,
                    label = if (en) "Rotate" else "旋转",
                    highlighted = false,
                    onClick = onRotatePage
                )
                ScanToolAction(
                    icon = Icons.Default.AutoFixHigh,
                    label = if (en) "Enhance" else "增强",
                    highlighted = activePage?.enhanced == true,
                    onClick = onToggleEnhance
                )
                ScanToolAction(
                    icon = if (hasDocCamera) Icons.Default.Videocam else Icons.Default.AddAPhoto,
                    label = if (hasDocCamera) (if (en) "DocCam" else "高拍加页") else (if (en) "Add Photo" else "拍照加页"),
                    highlighted = false,
                    onClick = if (hasDocCamera) onAddDocCameraPage else onAddCameraPage
                )
                if (hasHardwareScanner) {
                    ScanToolAction(
                        icon = Icons.Default.DocumentScanner,
                        label = if (en) "Scan More" else "扫描加页",
                        highlighted = false,
                        onClick = onAddHardwareScanPage
                    )
                }
                ScanToolAction(
                    icon = Icons.Default.Delete,
                    label = if (en) "Delete" else "删除",
                    highlighted = false,
                    onClick = onDeletePage
                )
            }

            // Output Format Switcher (PDF / JPEG)
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (en) "Export Format:" else "导出格式：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ScanOutputFormat.entries.forEach { fmt ->
                    FilterChip(
                        selected = uiState.scanSettings.outputFormat == fmt,
                        onClick = { onSelectFormat(fmt) },
                        label = { Text(fmt.label) }
                    )
                }
            }
        }
    }
}

@Composable
private fun ScanToolAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (highlighted) MaterialTheme.colorScheme.primaryContainer
                else Color.Transparent
            )
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        IconButton(onClick = onClick, modifier = Modifier.size(36.dp)) {
            Icon(
                icon,
                contentDescription = label,
                tint = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            color = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
