package com.smartprint.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.UsbOff
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smartprint.app.R
import com.smartprint.app.document.PageRangeParser
import com.smartprint.app.model.ColorMode
import com.smartprint.app.model.ConnectionType
import com.smartprint.app.model.DiscoveredPrinter
import com.smartprint.app.model.DiscoveredScanner
import com.smartprint.app.model.DriverLanguage
import com.smartprint.app.model.DuplexMode
import com.smartprint.app.model.InkMarker
import com.smartprint.app.model.OrientationMode
import com.smartprint.app.model.PagesPerSheet
import com.smartprint.app.model.PaperSize
import com.smartprint.app.model.PrintJobRecord
import com.smartprint.app.model.PrintJobStatus
import com.smartprint.app.model.PrintQuality
import com.smartprint.app.model.ScanColorMode
import com.smartprint.app.model.ScanOutputFormat
import com.smartprint.app.model.ScanResolution
import com.smartprint.app.model.ScanSource
import com.smartprint.app.scanner.DiscoveredDocCamera
import com.smartprint.app.ui.theme.BrandAmber
import com.smartprint.app.ui.theme.BrandGreen
import com.smartprint.app.ui.theme.BrandIndigo
import com.smartprint.app.ui.theme.BrandNavy
import com.smartprint.app.ui.theme.BrandPeriwinkle
import com.smartprint.app.ui.theme.BrandRed
import com.smartprint.app.ui.theme.SoftCardBg
import com.smartprint.app.ui.theme.SoftCardBorder
import com.smartprint.app.ui.theme.SoftNavBg
import com.smartprint.app.ui.theme.SoftPillBg
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartPrintRootScreen(
    viewModel: SmartPrintViewModel,
    appVersion: String = "",
    onPickDocumentOrImage: () -> Unit,
    onPickImages: () -> Unit,
    onPickImageForOcr: () -> Unit,
    onLaunchCameraScan: () -> Unit,
    onShareFile: (android.net.Uri, String) -> Unit,
    onOpenSystemPrintSettings: () -> Unit,
    onOpenAppSettings: () -> Unit = {},
    onCheckUpdate: () -> Unit = {}
) {
    val printers by viewModel.allPrinters.collectAsState()
    val selectedPrinter by viewModel.selectedPrinter.collectAsState()
    val scanners by viewModel.allScanners.collectAsState()
    val selectedScanner by viewModel.selectedScanner.collectAsState()
    val docCameras by viewModel.docCameras.collectAsState()
    val isWifiScanning by viewModel.isWifiScanning.collectAsState()
    val jobHistory by viewModel.jobHistory.collectAsState()
    val uiState by viewModel.uiState.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    var activeTab by remember { mutableIntStateOf(0) } // 0 = Print, 1 = Scan
    var showDevicesSheet by remember { mutableStateOf(false) }
    var showHistorySheet by remember { mutableStateOf(false) }
    var showAddIpDialog by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }
    var inspectPrinter by remember { mutableStateOf<DiscoveredPrinter?>(null) }

    LaunchedEffect(uiState.toastMessage) {
        val msg = uiState.toastMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearMessage()
        }
    }

    // Full-screen Document Preview & Print Settings workflow
    if (uiState.loadedDocument != null) {
        DocumentPrintPreviewScreen(
            uiState = uiState,
            selectedPrinter = selectedPrinter,
            allPrinters = printers,
            snackbarHostState = snackbarHostState,
            onBack = { viewModel.closeDocument() },
            onSelectPrinter = { viewModel.selectPrinter(it) },
            onOpenPrintersManager = { showDevicesSheet = true },
            onPageChange = { viewModel.setPreviewPage(it) },
            onUpdateSettings = { viewModel.updateSettings(it) },
            onPrint = {
                viewModel.startPrint { ok ->
                    if (ok) showHistorySheet = true
                }
            }
        )
        if (showDevicesSheet) {
            DevicesBottomSheet(
                isEnglish = uiState.isEnglish,
                printers = printers,
                selectedPrinterId = selectedPrinter?.id,
                scanners = scanners,
                selectedScannerId = selectedScanner?.id,
                docCameras = docCameras,
                isWifiScanning = isWifiScanning,
                onDismiss = { showDevicesSheet = false },
                onSelectPrinter = { viewModel.selectPrinter(it) },
                onSelectScanner = { viewModel.selectScanner(it) },
                onGrantUsb = { viewModel.requestUsbPermission(it) },
                onGrantDocCamUsb = { viewModel.requestDocCameraPermission(it) },
                onOpenDocCam = { showDevicesSheet = false; viewModel.openDocCamera() },
                onInspect = { inspectPrinter = it },
                onAddManualIp = { showAddIpDialog = true },
                onRefresh = { viewModel.refreshPrinters() }
            )
        }
        if (showAddIpDialog) {
            AddManualIpDialog(
                isProbing = uiState.isProbingIp,
                onDismiss = { showAddIpDialog = false },
                onConfirm = { ip ->
                    viewModel.probeManualIp(ip) { ok, _ ->
                        if (ok) showAddIpDialog = false
                    }
                }
            )
        }
        inspectPrinter?.let { target ->
            DriverDiagnosticDialog(printer = target, onDismiss = { inspectPrinter = null })
        }
        if (uiState.showCameraPermissionSettingsGuide) {
            CameraPermissionSettingsGuideDialog(
                isEnglish = uiState.isEnglish,
                onDismiss = { viewModel.dismissCameraPermissionSettingsGuide() },
                onOpenAppSettings = {
                    viewModel.dismissCameraPermissionSettingsGuide(clearPending = false)
                    onOpenAppSettings()
                }
            )
        }
        return
    }

    // Full-screen USB UVC Document Camera (高拍仪) Live Viewfinder
    if (uiState.isDocCameraOpen) {
        DocCameraScreen(
            uiState = uiState,
            camera = docCameras.firstOrNull(),
            snackbarHostState = snackbarHostState,
            onClose = { viewModel.closeDocCamera() },
            onSelectResolution = { viewModel.switchDocCameraResolution(it) },
            onRotate = { viewModel.rotateDocCameraPreview() },
            onToggleAutoCrop = {
                viewModel.updateScanSettings { it.copy(autoCropAndDeskew = !it.autoCropAndDeskew) }
            },
            onToggleEnhance = {
                viewModel.updateScanSettings { it.copy(enhanceDocument = !it.enhanceDocument) }
            },
            onCapture = { viewModel.captureDocCameraShot() },
            onFinishToReview = { viewModel.closeDocCamera() }
        )
        return
    }

    // Full-screen Offline OCR Result Viewer & Exporter
    if (uiState.showOcrResultScreen) {
        OcrResultScreen(
            uiState = uiState,
            snackbarHostState = snackbarHostState,
            onBack = { viewModel.closeOcrResultScreen() },
            onTextChange = { viewModel.updateOcrText(it) },
            onCopied = {
                viewModel.notifyMessage(if (uiState.isEnglish) "Copied to clipboard" else "已复制全部识别文字")
            },
            onExportDocx = { viewModel.exportOcrAsDocx() },
            onExportTxt = { viewModel.exportOcrAsTxt() },
            onExportSearchablePdf = { viewModel.exportOcrAsSearchablePdf() },
            onPrintCleanA4 = { viewModel.printOcrTextCleanA4() }
        )
        return
    }

    // Full-screen 4-Corner Perspective Crop & Straightening Editor
    val editingCropPage = uiState.editingCropPageId?.let { id ->
        uiState.scannedPages.firstOrNull { it.id == id }
    }
    if (editingCropPage != null) {
        DocumentCropScreen(
            page = editingCropPage,
            isEnglish = uiState.isEnglish,
            isApplying = uiState.isProcessingScanPage,
            snackbarHostState = snackbarHostState,
            onCancel = { viewModel.closeCropEditor() },
            onApply = { quad -> viewModel.applyCropQuadToEditingPage(quad) }
        )
        return
    }

    // Full-screen Scanned Document Review & Export workflow
    if (uiState.scannedPages.isNotEmpty()) {
        ScanReviewScreen(
            uiState = uiState,
            hasHardwareScanner = selectedScanner != null,
            hasDocCamera = docCameras.isNotEmpty(),
            snackbarHostState = snackbarHostState,
            onBack = { viewModel.closeScanReview() },
            onSelectPage = { viewModel.selectScanPage(it) },
            onCropPage = { viewModel.openCropEditorForActivePage() },
            onRotatePage = { viewModel.rotateActiveScanPage() },
            onToggleEnhance = { viewModel.toggleEnhanceActiveScanPage() },
            onDeletePage = { viewModel.deleteActiveScanPage() },
            onAddCameraPage = onLaunchCameraScan,
            onAddDocCameraPage = { viewModel.openDocCamera() },
            onAddHardwareScanPage = { viewModel.startHardwareScan() },
            onRunOcr = { viewModel.runOcrOnScannedPages() },
            onSelectFormat = { fmt -> viewModel.updateScanSettings { it.copy(outputFormat = fmt) } },
            onSaveToDevice = { viewModel.exportScannedDocument(uiState.scanSettings.outputFormat) },
            onShare = {
                viewModel.prepareShareScannedFile(uiState.scanSettings.outputFormat) { uri, mime ->
                    onShareFile(uri, mime)
                }
            },
            onPrintDirectly = { viewModel.printScannedPagesDirectly() }
        )
        return
    }

    val en = uiState.isEnglish

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .statusBarsPadding()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(top = 8.dp, bottom = 126.dp)
            ) {
                // Minimalist Header matching reference screenshots
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.illu_printer),
                        contentDescription = null,
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.White),
                        contentScale = ContentScale.Crop
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (en) "SmartPrint" else "智印助手",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            fontSize = 20.sp
                        )
                        Text(
                            text = when {
                                activeTab == 0 && en -> "Wi-Fi & USB Direct Print"
                                activeTab == 0 -> "Wi-Fi / USB 直连打印"
                                en -> "Scan"
                                else -> "扫描"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    IconButton(onClick = { viewModel.toggleLanguage() }) {
                        Icon(
                            Icons.Default.Translate,
                            contentDescription = "Language",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = { showHistorySheet = true }) {
                        Icon(
                            Icons.Default.History,
                            contentDescription = "History",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = { showAboutDialog = true }) {
                        Icon(
                            Icons.Default.Info,
                            contentDescription = "Info",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                // Top Device Status Card (matches reference rounded outlined container)
                DeviceConnectionStatusCard(
                    isEnglish = en,
                    isScanMode = activeTab == 1,
                    selectedPrinter = selectedPrinter,
                    selectedScanner = selectedScanner,
                    docCamera = docCameras.firstOrNull(),
                    printerCount = printers.size,
                    scannerCount = scanners.size,
                    isWifiScanning = isWifiScanning,
                    onClickCard = { showDevicesSheet = true },
                    onRefresh = { viewModel.refreshPrinters() },
                    onGrantUsb = { selectedPrinter?.let { viewModel.requestUsbPermission(it) } },
                    onGrantDocCamUsb = { docCameras.firstOrNull()?.let { viewModel.requestDocCameraPermission(it) } }
                )

                if (uiState.isLoadingDocument || uiState.isScanningDocument || uiState.isRunningOcr) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(4.dp))
                    )
                    val progressMsg = uiState.ocrProgressText.ifBlank { uiState.scanProgressText }
                    if (progressMsg.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = progressMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Center
                        )
                    }
                }

                Spacer(Modifier.height(20.dp))

                // Center Hero Section
                if (activeTab == 0) {
                    PrintHeroContent(
                        isEnglish = en,
                        onSelectDocumentsOrImages = onPickDocumentOrImage,
                        onPickMultipleImages = onPickImages,
                        onPrintTestPage = { viewModel.openTestPage() },
                        onOpenSystemPrintSettings = onOpenSystemPrintSettings
                    )
                } else {
                    ScanHeroContent(
                        isEnglish = en,
                        uiState = uiState,
                        selectedScanner = selectedScanner,
                        docCamera = docCameras.firstOrNull(),
                        onSelectFormat = { fmt -> viewModel.updateScanSettings { it.copy(outputFormat = fmt) } },
                        onUpdateScanSettings = { viewModel.updateScanSettings(it) },
                        onStartHardwareScan = { viewModel.startHardwareScan() },
                        onStartDocCameraScan = { viewModel.openDocCamera() },
                        onStartCameraScan = onLaunchCameraScan,
                        onPickImageForOcr = onPickImageForOcr
                    )
                }
            }

            // Floating Capsule Bottom Navigation (exact match to reference screenshots!)
            FloatingCapsuleNavBar(
                isEnglish = en,
                activeTab = activeTab,
                onSelectTab = { activeTab = it },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 18.dp)
            )
        }
    }

    if (showDevicesSheet) {
        DevicesBottomSheet(
            isEnglish = en,
            printers = printers,
            selectedPrinterId = selectedPrinter?.id,
            scanners = scanners,
            selectedScannerId = selectedScanner?.id,
            docCameras = docCameras,
            isWifiScanning = isWifiScanning,
            onDismiss = { showDevicesSheet = false },
            onSelectPrinter = { viewModel.selectPrinter(it) },
            onSelectScanner = { viewModel.selectScanner(it) },
            onGrantUsb = { viewModel.requestUsbPermission(it) },
            onGrantDocCamUsb = { viewModel.requestDocCameraPermission(it) },
            onOpenDocCam = { showDevicesSheet = false; viewModel.openDocCamera() },
            onInspect = { inspectPrinter = it },
            onAddManualIp = { showAddIpDialog = true },
            onRefresh = { viewModel.refreshPrinters() }
        )
    }

    if (showHistorySheet) {
        HistoryBottomSheet(
            isEnglish = en,
            jobs = jobHistory,
            onDismiss = { showHistorySheet = false },
            onCancelJob = { viewModel.cancelJob(it) }
        )
    }

    if (showAddIpDialog) {
        AddManualIpDialog(
            isProbing = uiState.isProbingIp,
            onDismiss = { showAddIpDialog = false },
            onConfirm = { ip ->
                viewModel.probeManualIp(ip) { ok, _ ->
                    if (ok) showAddIpDialog = false
                }
            }
        )
    }

    if (showAboutDialog) {
        AboutAndHelpDialog(
            isEnglish = en,
            appVersion = appVersion,
            selectedPrinter = selectedPrinter,
            onDismiss = { showAboutDialog = false },
            onOpenSystemPrintSettings = {
                showAboutDialog = false
                onOpenSystemPrintSettings()
            },
            onOpenDriverDiag = {
                showAboutDialog = false
                inspectPrinter = selectedPrinter
            },
            onCheckUpdate = {
                showAboutDialog = false
                onCheckUpdate()
            }
        )
    }

    inspectPrinter?.let { target ->
        DriverDiagnosticDialog(printer = target, onDismiss = { inspectPrinter = null })
    }

    if (uiState.showCameraPermissionSettingsGuide) {
        CameraPermissionSettingsGuideDialog(
            isEnglish = en,
            onDismiss = { viewModel.dismissCameraPermissionSettingsGuide() },
            onOpenAppSettings = {
                viewModel.dismissCameraPermissionSettingsGuide()
                onOpenAppSettings()
            }
        )
    }
}

@Composable
private fun CameraPermissionSettingsGuideDialog(
    isEnglish: Boolean,
    onDismiss: () -> Unit,
    onOpenAppSettings: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (isEnglish) "Camera Permission Required" else "需要开启相机权限")
        },
        text = {
            Text(
                if (isEnglish) {
                    "Android requires Camera permission before authorizing USB UVC document cameras. Please enable Camera permission in App Settings."
                } else {
                    "Android 9 及以上系统规定，访问 USB 高拍仪（UVC 视频设备）必须先授予「相机」权限。您之前拒绝了该权限，请前往应用设置页手动开启。"
                }
            )
        },
        confirmButton = {
            Button(onClick = onOpenAppSettings) {
                Text(if (isEnglish) "Open Settings" else "去设置开启")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(if (isEnglish) "Cancel" else "取消")
            }
        }
    )
}

@Composable
private fun DeviceConnectionStatusCard(
    isEnglish: Boolean,
    isScanMode: Boolean,
    selectedPrinter: DiscoveredPrinter?,
    selectedScanner: DiscoveredScanner?,
    docCamera: DiscoveredDocCamera?,
    printerCount: Int,
    scannerCount: Int,
    isWifiScanning: Boolean,
    onClickCard: () -> Unit,
    onRefresh: () -> Unit,
    onGrantUsb: () -> Unit,
    onGrantDocCamUsb: () -> Unit
) {
    val isConnected = if (isScanMode) (docCamera != null || selectedScanner != null) else selectedPrinter != null
    val isUsbPrinter = selectedPrinter?.connectionType == ConnectionType.USB_IPP ||
        selectedPrinter?.connectionType == ConnectionType.USB_RAW
    val needsUsbGrant = !isScanMode && isUsbPrinter && selectedPrinter?.hasUsbPermission == false
    val needsDocCamGrant = isScanMode && docCamera != null && !docCamera.hasPermission

    val title = when {
        isScanMode && docCamera != null -> docCamera.name
        isScanMode && selectedScanner != null -> selectedScanner.name
        isScanMode && selectedPrinter != null -> if (isEnglish) "Printer connected (no scanner)" else "已连打印机（无硬件扫描仪）"
        isScanMode -> if (isEnglish) "No scanner or doc camera" else "未连接扫描仪 / 高拍仪"
        selectedPrinter != null -> selectedPrinter.name
        else -> if (isEnglish) "No printer connected" else "未连接打印机"
    }

    val subtitle = when {
        isScanMode && docCamera != null -> {
            val resSummary = docCamera.supportedResolutions.firstOrNull()?.label?.let { " · 最高 $it" } ?: ""
            if (isEnglish) "USB UVC Document Camera$resSummary"
            else "USB 高拍仪 (UVC 免驱)$resSummary"
        }
        isScanMode && selectedScanner != null -> {
            val conn = if (isEnglish) selectedScanner.connectionType.labelEn else selectedScanner.connectionType.labelZh
            val extra = if (selectedScanner.capabilities.supportsAdf) " · ADF" else ""
            "$conn$extra"
        }
        isScanMode && selectedPrinter != null -> if (isEnglish) {
            "${selectedPrinter.name} is print-only. Connect a USB doc camera or use phone camera scan."
        } else {
            "${selectedPrinter.name} 仅支持打印，可插 USB 高拍仪或用手机拍照扫描"
        }
        isScanMode -> if (isEnglish) {
            "Plug in a USB UVC doc camera, connect an eSCL MFP, or scan via phone camera."
        } else {
            "可直连 USB 高拍仪 / Wi-Fi 一体机，或直接用下方手机拍照扫描"
        }
        selectedPrinter != null -> {
            val drv = selectedPrinter.driverMatch?.selectedDriver?.shortBadge ?: "AUTO"
            val dup = if (selectedPrinter.capabilities.supportsDuplex) {
                if (isEnglish) " · Duplex" else " · 自动双面"
            } else ""
            val more = if (printerCount > 1) " ($printerCount)" else ""
            "${selectedPrinter.connectionType.label} · $drv$dup$more"
        }
        else -> if (isEnglish) {
            "Connect via Wi-Fi or USB OTG adapter, or tap to add IP."
        } else {
            "请连接同一 Wi-Fi 或插入 USB OTG 打印线，点此添加 IP"
        }
    }

    val iconBg = if (isConnected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
    val iconTint = if (isConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable { onClickCard() },
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(
            1.dp,
            if (isConnected) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
            else MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)
        )
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(iconBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when {
                            isScanMode && docCamera != null -> Icons.Default.Videocam
                            isScanMode && selectedScanner != null -> Icons.Default.DocumentScanner
                            !isScanMode && isConnected && isUsbPrinter -> Icons.Default.Usb
                            !isScanMode && isConnected -> Icons.Default.Wifi
                            else -> Icons.Default.UsbOff
                        },
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Spacer(Modifier.width(14.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (isConnected) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(BrandGreen)
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(onClick = onRefresh) {
                    if (isWifiScanning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = BrandIndigo
                        )
                    } else {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = "Refresh",
                            tint = BrandIndigo
                        )
                    }
                }
            }

            if (needsUsbGrant) {
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = onGrantUsb,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = BrandIndigo)
                ) {
                    Icon(Icons.Default.Usb, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (isEnglish) "Grant USB Printer Permission" else "点击授权 USB 打印机连接")
                }
            }

            if (needsDocCamGrant) {
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = onGrantDocCamUsb,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = BrandIndigo)
                ) {
                    Icon(Icons.Default.Videocam, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (isEnglish) "Grant USB Document Camera Permission" else "点击授权 USB 高拍仪连接")
                }
            }

            if (!isScanMode && selectedPrinter != null && selectedPrinter.capabilities.markers.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                InkLevelsRow(selectedPrinter.capabilities.markers)
            }
        }
    }
}

@Composable
private fun PrintHeroContent(
    isEnglish: Boolean,
    onSelectDocumentsOrImages: () -> Unit,
    onPickMultipleImages: () -> Unit,
    onPrintTestPage: () -> Unit,
    onOpenSystemPrintSettings: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            modifier = Modifier.size(152.dp),
            shape = RoundedCornerShape(26.dp),
            color = Color.White,
            shadowElevation = 2.dp
        ) {
            Image(
                painter = painterResource(id = R.drawable.illu_printer),
                contentDescription = null,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(10.dp),
                contentScale = ContentScale.Fit
            )
        }

        Spacer(Modifier.height(18.dp))

        Text(
            text = if (isEnglish) "Ready to print" else "准备就绪，开始打印",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )

        Spacer(Modifier.height(8.dp))

        Text(
            text = if (isEnglish) {
                "Select any PDF, Word or image file to configure options and print directly via Wi-Fi or USB."
            } else {
                "选择 PDF、Word 或图片文档，配置份数、双面与纸张后通过 Wi-Fi 或 USB 直接打印。"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 12.dp)
        )

        Spacer(Modifier.height(18.dp))

        // Format Pill Badges matching reference screenshots
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("PDF", "DOC/DOCX", "JPG", "PNG", "TXT").forEach { tag ->
                FormatTagPill(text = tag, selected = false, onClick = null)
            }
        }

        Spacer(Modifier.height(22.dp))

        // Full-width Slate-Indigo Primary CTA Button
        Button(
            onClick = onSelectDocumentsOrImages,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = BrandIndigo,
                contentColor = Color.White
            )
        ) {
            Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text(
                text = if (isEnglish) "Select documents or images" else "选择文档或图片",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp
            )
        }

        Spacer(Modifier.height(12.dp))

        // Quiet secondary utilities row (keeps center uncluttered while preserving all capabilities)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            TextButton(onClick = onPickMultipleImages) {
                Text(
                    if (isEnglish) "Multi-Image" else "多图合并",
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium
                )
            }
            TextButton(onClick = onPrintTestPage) {
                Text(
                    if (isEnglish) "Test Page" else "打印测试页",
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium
                )
            }
            TextButton(onClick = onOpenSystemPrintSettings) {
                Text(
                    if (isEnglish) "System Print" else "系统打印服务",
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun ScanHeroContent(
    isEnglish: Boolean,
    uiState: PrintUiState,
    selectedScanner: DiscoveredScanner?,
    docCamera: DiscoveredDocCamera?,
    onSelectFormat: (ScanOutputFormat) -> Unit,
    onUpdateScanSettings: ((com.smartprint.app.model.ScanSettings) -> com.smartprint.app.model.ScanSettings) -> Unit,
    onStartHardwareScan: () -> Unit,
    onStartDocCameraScan: () -> Unit,
    onStartCameraScan: () -> Unit,
    onPickImageForOcr: () -> Unit
) {
    val scanSettings = uiState.scanSettings
    var showScanOptions by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            modifier = Modifier.size(134.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color.White,
            shadowElevation = 2.dp
        ) {
            Image(
                painter = painterResource(id = R.drawable.illu_scanner),
                contentDescription = null,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(8.dp),
                contentScale = ContentScale.Fit
            )
        }

        Spacer(Modifier.height(14.dp))

        Text(
            text = if (isEnglish) "Ready to scan" else "准备就绪，开始扫描",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )

        Spacer(Modifier.height(6.dp))

        Text(
            text = if (isEnglish) {
                "Scan via MFP, USB doc camera, or phone camera with offline OCR."
            } else {
                "支持一体机、USB 高拍仪连拍与手机拍照扫描，内置离线 OCR 识字。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 10.dp)
        )

        Spacer(Modifier.height(14.dp))

        // Selectable PDF / JPEG Format Pills + Scan Options + OCR badge
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ScanOutputFormat.entries.forEach { fmt ->
                FormatTagPill(
                    text = fmt.label,
                    selected = scanSettings.outputFormat == fmt,
                    onClick = { onSelectFormat(fmt) }
                )
            }
            FormatTagPill(
                text = "OCR",
                selected = false,
                onClick = onPickImageForOcr
            )
            FormatTagPill(
                text = "${scanSettings.resolution.dpi} DPI",
                selected = showScanOptions,
                onClick = { showScanOptions = !showScanOptions }
            )
        }

        AnimatedVisibility(visible = showScanOptions) {
            OutlinedCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OptionChipRow(
                        title = if (isEnglish) "Resolution" else "扫描分辨率",
                        options = ScanResolution.entries,
                        selected = scanSettings.resolution,
                        labelOf = { it.label },
                        onSelect = { r -> onUpdateScanSettings { it.copy(resolution = r) } }
                    )
                    OptionChipRow(
                        title = if (isEnglish) "Color Mode" else "色彩模式",
                        options = ScanColorMode.entries,
                        selected = scanSettings.colorMode,
                        labelOf = { if (isEnglish) it.labelEn else it.labelZh },
                        onSelect = { c -> onUpdateScanSettings { it.copy(colorMode = c) } }
                    )
                    OptionChipRow(
                        title = if (isEnglish) "Paper Source" else "一体机进纸方式",
                        options = ScanSource.entries,
                        selected = scanSettings.source,
                        labelOf = { if (isEnglish) it.labelEn else it.labelZh },
                        onSelect = { s -> onUpdateScanSettings { it.copy(source = s) } }
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            if (isEnglish) "Auto perspective deskew & crop" else "拍照自动透视矫正与裁剪",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Switch(
                            checked = scanSettings.autoCropAndDeskew,
                            onCheckedChange = { checked -> onUpdateScanSettings { it.copy(autoCropAndDeskew = checked) } }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            if (isEnglish) "Auto B&W document enhancement" else "拍摄后自动文档去底灰增强",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Switch(
                            checked = scanSettings.enhanceDocument,
                            onCheckedChange = { checked -> onUpdateScanSettings { it.copy(enhanceDocument = checked) } }
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // Smart Primary Hardware Scan Button: prefers connected USB 高拍仪 or eSCL Scanner
        val useDocCamPrimary = docCamera != null
        val canPrimaryScan = (useDocCamPrimary || selectedScanner != null) && !uiState.isScanningDocument
        val isDark = androidx.compose.foundation.isSystemInDarkTheme()
        Button(
            onClick = { if (useDocCamPrimary) onStartDocCameraScan() else onStartHardwareScan() },
            enabled = canPrimaryScan,
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = BrandIndigo,
                contentColor = Color.White,
                disabledContainerColor = if (isDark) Color(0xFF232C40) else Color(0xFFDFDFE5),
                disabledContentColor = if (isDark) Color(0xFF7B879E) else Color(0xFF9196A1)
            )
        ) {
            Icon(
                imageVector = if (useDocCamPrimary) Icons.Default.Videocam else Icons.Default.DocumentScanner,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = when {
                    uiState.isScanningDocument -> if (isEnglish) "Scanning..." else "正在扫描中..."
                    useDocCamPrimary -> if (isEnglish) "Open USB Document Camera" else "启动 USB 高拍仪实时扫描"
                    else -> if (isEnglish) "Start scan" else "开始扫描（多功能一体机）"
                },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp
            )
        }

        Spacer(Modifier.height(10.dp))

        // Quick 2-button row: USB 高拍仪 | 手机拍照扫描
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onStartDocCameraScan,
                modifier = Modifier
                    .weight(1f)
                    .height(46.dp),
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
                border = BorderStroke(1.2.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f))
            ) {
                Icon(Icons.Default.Videocam, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (isEnglish) "Doc Camera" else "高拍仪扫描",
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
            OutlinedButton(
                onClick = onStartCameraScan,
                modifier = Modifier
                    .weight(1f)
                    .height(46.dp),
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
                border = BorderStroke(1.2.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f))
            ) {
                Icon(Icons.Default.CameraAlt, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (isEnglish) "Phone Scan" else "手机拍照扫描",
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }

        Spacer(Modifier.height(2.dp))

        TextButton(onClick = onPickImageForOcr) {
            Text(
                text = if (isEnglish) "Gallery Image OCR (Word / TXT / PDF)"
                else "相册选图离线 OCR 识字（Word / 双层 PDF）",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun FormatTagPill(
    text: String,
    selected: Boolean,
    onClick: (() -> Unit)?
) {
    val bg = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
    val fg = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    val baseModifier = Modifier
        .clip(RoundedCornerShape(8.dp))
        .background(bg)
        .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
        .padding(horizontal = 12.dp, vertical = 6.dp)

    Box(modifier = baseModifier) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
            color = fg
        )
    }
}

@Composable
private fun FloatingCapsuleNavBar(
    isEnglish: Boolean,
    activeTab: Int,
    onSelectTab: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .shadow(elevation = 10.dp, shape = RoundedCornerShape(36.dp), clip = false),
        shape = RoundedCornerShape(36.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
    ) {
        Row(
            modifier = Modifier.padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CapsuleNavItem(
                icon = Icons.Default.Print,
                label = if (isEnglish) "Print" else "打印",
                selected = activeTab == 0,
                onClick = { onSelectTab(0) }
            )
            CapsuleNavItem(
                icon = Icons.Default.DocumentScanner,
                label = if (isEnglish) "Scan" else "扫描",
                selected = activeTab == 1,
                onClick = { onSelectTab(1) }
            )
        }
    }
}

@Composable
private fun CapsuleNavItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val activeBg = if (androidx.compose.foundation.isSystemInDarkTheme()) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        BrandPeriwinkle
    }
    val activeContent = if (androidx.compose.foundation.isSystemInDarkTheme()) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        BrandNavy
    }
    val inactiveContent = MaterialTheme.colorScheme.onSurfaceVariant

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(30.dp))
            .background(if (selected) activeBg else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (selected) activeContent else inactiveContent,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) activeContent else inactiveContent
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DevicesBottomSheet(
    isEnglish: Boolean,
    printers: List<DiscoveredPrinter>,
    selectedPrinterId: String?,
    scanners: List<DiscoveredScanner>,
    selectedScannerId: String?,
    docCameras: List<DiscoveredDocCamera>,
    isWifiScanning: Boolean,
    onDismiss: () -> Unit,
    onSelectPrinter: (DiscoveredPrinter) -> Unit,
    onSelectScanner: (DiscoveredScanner) -> Unit,
    onGrantUsb: (DiscoveredPrinter) -> Unit,
    onGrantDocCamUsb: (DiscoveredDocCamera) -> Unit,
    onOpenDocCam: () -> Unit,
    onInspect: (DiscoveredPrinter) -> Unit,
    onAddManualIp: () -> Unit,
    onRefresh: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isEnglish) "Printers, Scanners & DocCam" else "打印机 · 扫描仪 · 高拍仪",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (isWifiScanning) {
                            if (isEnglish) "Scanning LAN & USB..." else "正在扫描局域网与 USB 设备..."
                        } else {
                            if (isEnglish) "${printers.size} printer(s), ${scanners.size + docCameras.size} scanner(s)"
                            else "已发现 ${printers.size} 台打印机 · ${scanners.size} 台一体机 · ${docCameras.size} 台高拍仪"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    AssistChip(
                        onClick = onAddManualIp,
                        label = { Text(if (isEnglish) "Add IP" else "添加 IP", maxLines = 1) },
                        leadingIcon = { Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )
                    IconButton(onClick = onRefresh) {
                        if (isWifiScanning) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                        }
                    }
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(380.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (printers.isNotEmpty()) {
                    item {
                        Text(
                            if (isEnglish) "Printers" else "可用打印机",
                            style = MaterialTheme.typography.labelLarge,
                            color = BrandIndigo,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    items(printers, key = { it.id }) { printer ->
                        PrinterListCard(
                            printer = printer,
                            isSelected = printer.id == selectedPrinterId,
                            onClick = { onSelectPrinter(printer) },
                            onGrantUsb = { onGrantUsb(printer) },
                            onInspect = { onInspect(printer) }
                        )
                    }
                }

                if (docCameras.isNotEmpty()) {
                    item {
                        Text(
                            if (isEnglish) "USB UVC Document Cameras" else "USB 高拍仪 (UVC 免驱)",
                            style = MaterialTheme.typography.labelLarge,
                            color = BrandIndigo,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    items(docCameras, key = { "cam_${it.deviceId}" }) { cam ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.5.dp, BrandIndigo)
                        ) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Videocam, contentDescription = null, tint = BrandIndigo)
                                    Spacer(Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(cam.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                        Text(
                                            if (cam.supportedResolutions.isNotEmpty()) {
                                                "支持 ${cam.supportedResolutions.take(3).joinToString(" / ") { it.label }}"
                                            } else {
                                                "USB UVC 视频设备 (VID:${cam.vendorId.toString(16)})"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (cam.hasPermission) {
                                        TextButton(onClick = onOpenDocCam) { Text("启动") }
                                    }
                                }
                                if (!cam.hasPermission) {
                                    Button(
                                        onClick = { onGrantDocCamUsb(cam) },
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(10.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = BrandIndigo)
                                    ) {
                                        Text("点击授权 USB 高拍仪")
                                    }
                                }
                            }
                        }
                    }
                }

                if (scanners.isNotEmpty()) {
                    item {
                        Text(
                            if (isEnglish) "eSCL / AirScan Scanners" else "硬件扫描仪 (eSCL / AirScan)",
                            style = MaterialTheme.typography.labelLarge,
                            color = BrandIndigo,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    items(scanners, key = { it.id }) { sc ->
                        val selected = sc.id == selectedScannerId
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectScanner(sc) },
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) BrandIndigo else SoftCardBorder)
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.DocumentScanner, contentDescription = null, tint = BrandIndigo)
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(sc.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    Text(
                                        "${if (isEnglish) sc.connectionType.labelEn else sc.connectionType.labelZh} · ${sc.capabilities.supportedDpis.joinToString("/")} DPI",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (selected) Icon(Icons.Default.CheckCircle, contentDescription = null, tint = BrandGreen)
                            }
                        }
                    }
                }

                if (printers.isEmpty() && scanners.isEmpty() && docCameras.isEmpty()) {
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Column(
                                modifier = Modifier.padding(18.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.Default.Print, contentDescription = null, modifier = Modifier.size(36.dp), tint = BrandIndigo)
                                Text(
                                    if (isEnglish) "No devices found yet" else "暂未发现打印或扫描设备",
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    if (isEnglish) {
                                        "Connect via Wi-Fi, plug in a USB OTG printer or UVC document camera, or tap Add IP above."
                                    } else {
                                        "• Wi-Fi：确保手机与打印机/一体机在同一局域网\n• USB：插入 OTG 打印机或 USB UVC 高拍仪自动识别\n• 跨网段：点击右上角「添加 IP」探测 631 / 9100 端口"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistoryBottomSheet(
    isEnglish: Boolean,
    jobs: List<PrintJobRecord>,
    onDismiss: () -> Unit,
    onCancelJob: (PrintJobRecord) -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = if (isEnglish) "Print History" else "打印队列与历史记录",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            if (jobs.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (isEnglish) "No print jobs yet" else "暂无打印记录",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(340.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(jobs, key = { it.id }) { job ->
                        JobRecordCard(record = job, onCancel = { onCancelJob(job) })
                    }
                }
            }
        }
    }
}

@Composable
private fun PrinterListCard(
    printer: DiscoveredPrinter,
    isSelected: Boolean,
    onClick: () -> Unit,
    onGrantUsb: () -> Unit,
    onInspect: () -> Unit
) {
    val border = if (isSelected) BorderStroke(2.dp, BrandIndigo)
    else BorderStroke(1.dp, SoftCardBorder.copy(alpha = 0.6f))

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() },
        shape = RoundedCornerShape(16.dp),
        border = border,
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) BrandPeriwinkle.copy(alpha = 0.16f)
            else MaterialTheme.colorScheme.surface
        )
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (printer.connectionType == ConnectionType.USB_IPP ||
                        printer.connectionType == ConnectionType.USB_RAW
                    ) Icons.Default.Usb else Icons.Default.Wifi,
                    contentDescription = null,
                    tint = BrandIndigo
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(printer.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "${printer.brand.displayName} · ${printer.connectionSummary}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (isSelected) Icon(Icons.Default.CheckCircle, contentDescription = null, tint = BrandGreen)
            }

            val match = printer.driverMatch
            if (match != null) {
                Surface(shape = RoundedCornerShape(10.dp), color = SoftCardBg) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "已适配：${match.selectedDriver.displayName} (${match.confidence}%)",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = BrandIndigo
                            )
                            Text(
                                match.reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = onInspect) { Text("详情") }
                    }
                }
            }

            if ((printer.connectionType == ConnectionType.USB_IPP || printer.connectionType == ConnectionType.USB_RAW) &&
                !printer.hasUsbPermission
            ) {
                Button(
                    onClick = onGrantUsb,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = BrandIndigo)
                ) {
                    Text("授权 USB 访问并读取型号/驱动能力")
                }
            }
        }
    }
}

@Composable
private fun JobRecordCard(
    record: PrintJobRecord,
    onCancel: () -> Unit
) {
    val statusColor = when (record.status) {
        PrintJobStatus.COMPLETED -> BrandGreen
        PrintJobStatus.FAILED -> BrandRed
        PrintJobStatus.CANCELED -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> BrandIndigo
    }
    val timeStr = remember(record.timestampMs) {
        SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(record.timestampMs))
    }

    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = when (record.status) {
                        PrintJobStatus.COMPLETED -> Icons.Default.CheckCircle
                        PrintJobStatus.FAILED -> Icons.Default.Error
                        else -> Icons.Default.Print
                    },
                    contentDescription = null,
                    tint = statusColor,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = record.documentName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(timeStr, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                "${record.printerName} · ${record.driverUsed.shortBadge} 驱动 · ${record.pageCount}页 × ${record.copies}份",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (record.status == PrintJobStatus.PREPARING || record.status == PrintJobStatus.SENDING || record.status == PrintJobStatus.PRINTING) {
                LinearProgressIndicator(progress = { record.progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    record.detailMessage.ifBlank { record.status.label },
                    style = MaterialTheme.typography.bodySmall,
                    color = statusColor,
                    modifier = Modifier.weight(1f)
                )
                if (record.remoteJobId != null && (record.status == PrintJobStatus.PRINTING || record.status == PrintJobStatus.COMPLETED)) {
                    TextButton(onClick = onCancel) { Text("取消任务") }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DocumentPrintPreviewScreen(
    uiState: PrintUiState,
    selectedPrinter: DiscoveredPrinter?,
    allPrinters: List<DiscoveredPrinter>,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onSelectPrinter: (DiscoveredPrinter) -> Unit,
    onOpenPrintersManager: () -> Unit,
    onPageChange: (Int) -> Unit,
    onUpdateSettings: ((com.smartprint.app.model.PrintSettings) -> com.smartprint.app.model.PrintSettings) -> Unit,
    onPrint: () -> Unit
) {
    val doc = uiState.loadedDocument ?: return
    val settings = uiState.settings
    var showAdvancedDriver by remember { mutableStateOf(false) }

    BackHandler(enabled = !uiState.isPrinting) {
        onBack()
    }

    val selectedPagesCount = remember(settings.pageRangeText, doc.pageCount) {
        PageRangeParser.parse(settings.pageRangeText, doc.pageCount)
            .map { it.size }
            .getOrDefault(doc.pageCount)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                title = {
                    Column {
                        Text(
                            text = doc.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${doc.sourceType} · 共 ${doc.pageCount} 页",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 6.dp, shadowElevation = 8.dp) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    if (uiState.isPrinting) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                    }
                    Button(
                        onClick = onPrint,
                        enabled = !uiState.isPrinting && selectedPrinter != null && uiState.pageRangeError == null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = BrandIndigo)
                    ) {
                        Icon(Icons.Default.Print, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        val driverLabel = (settings.driverOverride
                            ?: selectedPrinter?.driverMatch?.selectedDriver)?.shortBadge ?: "自动"
                        Text(
                            text = if (uiState.isPrinting) {
                                "正在渲染并发送到打印机..."
                            } else if (selectedPrinter == null) {
                                "请先连接一台打印机"
                            } else {
                                "立即打印 ($selectedPagesCount 页 × ${settings.copies} 份 · $driverLabel)"
                            },
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Document Live Preview Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = SoftCardBg)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.76f)
                            .aspectRatio(210f / 297f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.White),
                        contentAlignment = Alignment.Center
                    ) {
                        val bmp = uiState.previewBitmap
                        if (bmp != null && !bmp.isRecycled) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "文档预览",
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit
                            )
                        } else {
                            CircularProgressIndicator()
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        IconButton(
                            onClick = { onPageChange(uiState.previewPageIndex - 1) },
                            enabled = uiState.previewPageIndex > 0
                        ) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "上一页")
                        }
                        Text(
                            text = "第 ${uiState.previewPageIndex + 1} / ${doc.pageCount} 页",
                            style = MaterialTheme.typography.labelLarge
                        )
                        IconButton(
                            onClick = { onPageChange(uiState.previewPageIndex + 1) },
                            enabled = uiState.previewPageIndex < doc.pageCount - 1
                        ) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "下一页")
                        }
                    }
                }
            }

            // Target Printer Picker
            OutlinedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("目标打印机", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                        TextButton(onClick = onOpenPrintersManager) { Text("扫描/添加") }
                    }
                    if (allPrinters.isEmpty()) {
                        Text(
                            "未检测到打印机，请点击右上角「扫描/添加」连接 Wi-Fi 或 USB 打印机。",
                            style = MaterialTheme.typography.bodySmall,
                            color = BrandRed
                        )
                    } else {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            allPrinters.forEach { p ->
                                FilterChip(
                                    selected = p.id == selectedPrinter?.id,
                                    onClick = { onSelectPrinter(p) },
                                    label = { Text("${p.name} (${p.driverMatch?.selectedDriver?.shortBadge ?: "自动"})") }
                                )
                            }
                        }
                    }
                }
            }

            // Copies & Page Range
            OutlinedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("打印份数", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { onUpdateSettings { it.copy(copies = (it.copies - 1).coerceAtLeast(1)) } },
                                enabled = settings.copies > 1
                            ) { Icon(Icons.Default.Remove, contentDescription = "减少") }
                            Text(
                                "${settings.copies}",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 8.dp)
                            )
                            IconButton(
                                onClick = { onUpdateSettings { it.copy(copies = (it.copies + 1).coerceAtMost(99)) } }
                            ) { Icon(Icons.Default.Add, contentDescription = "增加") }
                        }
                    }

                    OutlinedTextField(
                        value = settings.pageRangeText,
                        onValueChange = { txt -> onUpdateSettings { it.copy(pageRangeText = txt) } },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("页码范围（留空打印全部 ${doc.pageCount} 页）") },
                        placeholder = { Text("例如：1-3, 5") },
                        isError = uiState.pageRangeError != null,
                        supportingText = uiState.pageRangeError?.let { err -> { Text(err) } }
                    )
                }
            }

            // Paper, Color, Duplex, Orientation, N-up, Quality
            OutlinedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OptionChipRow(
                        title = "纸张尺寸",
                        options = PaperSize.entries,
                        selected = settings.paperSize,
                        labelOf = { it.displayName },
                        onSelect = { v -> onUpdateSettings { it.copy(paperSize = v) } }
                    )
                    OptionChipRow(
                        title = "色彩模式",
                        options = ColorMode.entries,
                        selected = settings.colorMode,
                        labelOf = { it.displayName },
                        onSelect = { v -> onUpdateSettings { it.copy(colorMode = v) } }
                    )
                    OptionChipRow(
                        title = when {
                            selectedPrinter?.capabilities?.duplexCapabilityKnown == true &&
                                !selectedPrinter.capabilities.supportsDuplex -> "单双面（当前打印机仅支持单面）"
                            selectedPrinter?.capabilities?.supportsDuplex == true -> "单双面（已识别支持自动双面）"
                            else -> "单双面（需打印机硬件支持）"
                        },
                        options = DuplexMode.entries,
                        selected = settings.duplexMode,
                        labelOf = { it.displayName },
                        onSelect = { v -> onUpdateSettings { it.copy(duplexMode = v) } }
                    )
                    OptionChipRow(
                        title = "方向",
                        options = OrientationMode.entries,
                        selected = settings.orientation,
                        labelOf = { it.displayName },
                        onSelect = { v -> onUpdateSettings { it.copy(orientation = v) } }
                    )
                    OptionChipRow(
                        title = "多页合一（拼版省纸）",
                        options = PagesPerSheet.entries,
                        selected = settings.pagesPerSheet,
                        labelOf = { it.displayName },
                        onSelect = { v -> onUpdateSettings { it.copy(pagesPerSheet = v) } }
                    )
                    OptionChipRow(
                        title = "打印精度",
                        options = PrintQuality.entries,
                        selected = settings.quality,
                        labelOf = { it.displayName },
                        onSelect = { v -> onUpdateSettings { it.copy(quality = v) } }
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("自适应缩放至纸张边界", style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = settings.fitToPage,
                            onCheckedChange = { checked -> onUpdateSettings { it.copy(fitToPage = checked) } }
                        )
                    }
                }
            }

            // Smart Driver Override
            OutlinedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showAdvancedDriver = !showAdvancedDriver },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Tune, contentDescription = null, tint = BrandIndigo)
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text("驱动适配引擎", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                val currentDriver = settings.driverOverride ?: selectedPrinter?.driverMatch?.selectedDriver
                                Text(
                                    text = if (settings.driverOverride == null) {
                                        "自动推荐：${currentDriver?.displayName ?: "待连接"}"
                                    } else {
                                        "手动指定：${currentDriver?.displayName}"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Text(
                            if (showAdvancedDriver) "收起" else "手动切换",
                            style = MaterialTheme.typography.labelMedium,
                            color = BrandIndigo
                        )
                    }

                    AnimatedVisibility(visible = showAdvancedDriver) {
                        Column(modifier = Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val manualChoices = listOf<DriverLanguage?>(
                                null,
                                DriverLanguage.PDF,
                                DriverLanguage.PCLM,
                                DriverLanguage.PWG_RASTER,
                                DriverLanguage.URF,
                                DriverLanguage.PCL5E_RASTER,
                                DriverLanguage.JPEG
                            )
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                manualChoices.forEach { drv ->
                                    FilterChip(
                                        selected = settings.driverOverride == drv,
                                        onClick = { onUpdateSettings { it.copy(driverOverride = drv) } },
                                        label = { Text(drv?.shortBadge ?: "自动适配") }
                                    )
                                }
                            }
                            Text(
                                text = (settings.driverOverride ?: selectedPrinter?.driverMatch?.selectedDriver)?.description
                                    ?: "根据打印机实际协议能力自动匹配最佳驱动",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun <T> OptionChipRow(
    title: String,
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            options.forEach { option ->
                FilterChip(
                    selected = option == selected,
                    onClick = { onSelect(option) },
                    label = { Text(labelOf(option)) }
                )
            }
        }
    }
}

@Composable
private fun InkLevelsRow(markers: List<InkMarker>) {
    val valid = markers.filter { it.level in 0..100 }.take(4)
    if (valid.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("耗材余量", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            valid.forEach { marker ->
                val barColor = runCatching {
                    marker.colorHex?.let { Color(android.graphics.Color.parseColor(it)) }
                }.getOrNull() ?: BrandIndigo
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(barColor))
                        Spacer(Modifier.width(4.dp))
                        Text("${marker.level}%", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                    }
                    LinearProgressIndicator(
                        progress = { marker.level / 100f },
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                        color = barColor
                    )
                }
            }
        }
    }
}

@Composable
private fun AboutAndHelpDialog(
    isEnglish: Boolean,
    appVersion: String,
    selectedPrinter: DiscoveredPrinter?,
    onDismiss: () -> Unit,
    onOpenSystemPrintSettings: () -> Unit,
    onOpenDriverDiag: () -> Unit,
    onCheckUpdate: () -> Unit
) {
    val versionSuffix = if (appVersion.isNotBlank()) " v$appVersion" else ""
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isEnglish) "About SmartPrint$versionSuffix" else "关于智印助手$versionSuffix") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    if (isEnglish) {
                        "Supports Wi-Fi (IPP / IPPS / RAW 9100 / eSCL AirScan) and USB OTG (IPP-over-USB / PCL5e / eSCL) for HP, Canon, Epson, Brother, and more."
                    } else {
                        "支持惠普、佳能、爱普生、兄弟、奔图等家用/办公 A4 打印与一体机扫描：\n" +
                            "• 打印引擎：原生 PDF / PCLm / PWG Raster / URF / PCL 5e\n" +
                            "• 扫描引擎：Wi-Fi & USB eSCL (AirScan) + 手机拍照扫描转 PDF/JPEG\n" +
                            "• 系统集成：支持微信、WPS「用其他应用打开」及系统打印服务"
                    },
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedButton(onClick = onCheckUpdate, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.SystemUpdate, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (isEnglish) "Check for Updates" else "检查更新")
                }
                if (selectedPrinter != null) {
                    OutlinedButton(onClick = onOpenDriverDiag, modifier = Modifier.fillMaxWidth()) {
                        Text(if (isEnglish) "Inspect Current Printer Driver" else "查看当前打印机驱动诊断")
                    }
                }
                OutlinedButton(onClick = onOpenSystemPrintSettings, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (isEnglish) "Open Android Print Settings" else "开启系统打印服务")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(if (isEnglish) "Close" else "关闭") }
        }
    )
}

@Composable
private fun AddManualIpDialog(
    isProbing: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var ipText by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!isProbing) onDismiss() },
        title = { Text("手动添加局域网设备") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "输入打印机/一体机 IP 地址（如 192.168.1.50），将自动探测 IPP (631)、IPPS、RAW (9100) 与 eSCL 扫描服务。",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = ipText,
                    onValueChange = { ipText = it },
                    label = { Text("设备 IP 或 IP:端口") },
                    placeholder = { Text("192.168.1.100") },
                    singleLine = true,
                    enabled = !isProbing,
                    modifier = Modifier.fillMaxWidth()
                )
                if (isProbing) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("正在探测协议与能力...", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(ipText) },
                enabled = !isProbing && ipText.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = BrandIndigo)
            ) { Text("智能探测并添加") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isProbing) { Text("取消") }
        }
    )
}

@Composable
private fun DriverDiagnosticDialog(
    printer: DiscoveredPrinter,
    onDismiss: () -> Unit
) {
    val caps = printer.capabilities
    val match = printer.driverMatch
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("驱动自动适配诊断") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DiagRow("打印机名称", printer.name)
                DiagRow("识别品牌", printer.brand.displayName)
                DiagRow("识别型号", printer.model)
                DiagRow("连接通道", printer.connectionSummary)
                DiagRow("打印机状态", caps.stateLabel)
                HorizontalDivider()
                DiagRow("自动选定驱动", match?.selectedDriver?.displayName ?: "未知")
                DiagRow("匹配置信度", "${match?.confidence ?: 0}%")
                DiagRow("适配依据", match?.reason ?: "-")
                if (!match?.warning.isNullOrBlank()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Warning, contentDescription = null, tint = BrandAmber, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(match!!.warning!!, style = MaterialTheme.typography.bodySmall, color = BrandAmber)
                    }
                }
                HorizontalDivider()
                DiagRow("支持分辨率", caps.supportedDpis.joinToString(", ") { "${it} DPI" })
                DiagRow("彩色 / 双面", "${if (caps.supportsColor) "支持彩色" else "仅黑白"} / ${if (caps.supportsDuplex) "支持双面" else "单面/未知"}")
                if (caps.supportedFormats.isNotEmpty()) {
                    DiagRow("IPP 支持格式", caps.supportedFormats.joinToString("\n"))
                }
                if (caps.rawCommandSets.isNotEmpty()) {
                    DiagRow("IEEE 1284 指令集", caps.rawCommandSets.joinToString(", "))
                }
                if (!caps.ieee1284DeviceId.isNullOrBlank()) {
                    DiagRow("原始硬件 ID", caps.ieee1284DeviceId)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}

@Composable
private fun DiagRow(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
    }
}
