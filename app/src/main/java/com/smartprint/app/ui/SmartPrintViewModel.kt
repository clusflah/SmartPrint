package com.smartprint.app.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.smartprint.app.SmartPrintApp
import com.smartprint.app.document.LoadedDocument
import com.smartprint.app.document.PageRangeParser
import com.smartprint.app.model.ColorMode
import com.smartprint.app.model.DiscoveredPrinter
import com.smartprint.app.model.DiscoveredScanner
import com.smartprint.app.model.DocumentQuad
import com.smartprint.app.model.DuplexMode
import com.smartprint.app.model.PrintJobRecord
import com.smartprint.app.model.PrintSettings
import com.smartprint.app.model.ScanOutputFormat
import com.smartprint.app.model.ScanSettings
import com.smartprint.app.model.ScannedPage
import com.smartprint.app.ocr.OcrPageResult
import com.smartprint.app.scanner.DiscoveredDocCamera
import com.smartprint.app.scanner.UvcAuthRequestResult
import com.smartprint.app.scanner.UvcDescriptorParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

data class PrintUiState(
    val isEnglish: Boolean = false,
    val loadedDocument: LoadedDocument? = null,
    val previewBitmap: Bitmap? = null,
    val previewPageIndex: Int = 0,
    val isLoadingDocument: Boolean = false,
    val isPrinting: Boolean = false,
    val isProbingIp: Boolean = false,
    val settings: PrintSettings = PrintSettings(),
    val pageRangeError: String? = null,
    // Scan state
    val scanSettings: ScanSettings = ScanSettings(),
    val isScanningDocument: Boolean = false,
    val isProcessingScanPage: Boolean = false,
    val scanProgressText: String = "",
    val scannedPages: List<ScannedPage> = emptyList(),
    val activeScanPageIndex: Int = 0,
    val editingCropPageId: String? = null,
    val isExportingScan: Boolean = false,
    // USB UVC Document Camera (高拍仪) state
    val isDocCameraOpen: Boolean = false,
    val docCameraPreviewBitmap: Bitmap? = null,
    val docCameraActiveFrame: UvcDescriptorParser.UvcFrameOption? = null,
    val docCameraActualSize: Pair<Int, Int>? = null,
    val docCameraRotationDeg: Int = 0,
    val docCameraError: String? = null,
    val docCameraHealthWarning: String? = null,
    val docCameraDiagnostics: String? = null,
    val docCameraFps: Int = 0,
    // Offline OCR state
    val isRunningOcr: Boolean = false,
    val ocrProgressText: String = "",
    val ocrResults: List<OcrPageResult> = emptyList(),
    val ocrEditableText: String = "",
    val showOcrResultScreen: Boolean = false,
    val showCameraPermissionSettingsGuide: Boolean = false,
    val toastMessage: String? = null
)

class SmartPrintViewModel(application: Application) : AndroidViewModel(application) {

    private val pipeline = (application as SmartPrintApp).printPipelineManager

    val allPrinters: StateFlow<List<DiscoveredPrinter>> = pipeline.allPrinters
    val selectedPrinter: StateFlow<DiscoveredPrinter?> = pipeline.selectedPrinter
    val allScanners: StateFlow<List<DiscoveredScanner>> = pipeline.allScanners
    val selectedScanner: StateFlow<DiscoveredScanner?> = pipeline.selectedScanner
    val docCameras: StateFlow<List<DiscoveredDocCamera>> = pipeline.docCameras
    val isWifiScanning: StateFlow<Boolean> = pipeline.isWifiScanning
    val jobHistory: StateFlow<List<PrintJobRecord>> = pipeline.jobHistory

    private val _uiState = MutableStateFlow(PrintUiState())
    val uiState: StateFlow<PrintUiState> = _uiState.asStateFlow()

    private var fpsCounter = 0
    private var lastFpsWindowMs = System.currentTimeMillis()
    private var pendingAuthDocCameraId: Int? = null
    private var docCameraDecodeJob: Job? = null
    private var docCameraFrameChannel: Channel<ByteArray>? = null
    private val docCameraPrefs = application.getSharedPreferences(
        "smartprint_doc_camera_prefs",
        Context.MODE_PRIVATE
    )
    private var activeDocCameraPrefKey: String? = null

    private val _requestCameraPermissionTrigger = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val requestCameraPermissionTrigger: SharedFlow<Unit> = _requestCameraPermissionTrigger.asSharedFlow()

    init {
        pipeline.startDiscovery()
        viewModelScope.launch {
            pipeline.usbCameraDiscovery.permissionEvents.collect { event ->
                if (event.granted) {
                    _uiState.update { it.copy(showCameraPermissionSettingsGuide = false) }
                    postMessage(
                        if (_uiState.value.isEnglish) {
                            "USB Document Camera authorized. Tap Start to preview."
                        } else {
                            "USB 高拍仪已授权，可点击「启动」开始预览"
                        }
                    )
                } else if (!event.errorMessage.isNullOrBlank()) {
                    postMessage(event.errorMessage)
                }
            }
        }
    }

    fun toggleLanguage() {
        _uiState.update { it.copy(isEnglish = !it.isEnglish) }
    }

    fun refreshPrinters() {
        pipeline.refreshAll()
        postMessage(if (_uiState.value.isEnglish) "Scanning Wi-Fi & USB devices..." else "正在扫描 Wi-Fi 与 USB 设备...")
    }

    fun selectPrinter(printer: DiscoveredPrinter) {
        pipeline.selectPrinter(printer.id)
        _uiState.update { st ->
            var nextSettings = st.settings
            if (printer.capabilities.duplexCapabilityKnown &&
                !printer.capabilities.supportsDuplex &&
                nextSettings.duplexMode != DuplexMode.ONE_SIDED
            ) {
                nextSettings = nextSettings.copy(duplexMode = DuplexMode.ONE_SIDED)
            }
            if (!printer.capabilities.supportsColor && nextSettings.colorMode == ColorMode.COLOR) {
                nextSettings = nextSettings.copy(colorMode = ColorMode.MONOCHROME)
            }
            st.copy(settings = nextSettings.copy(driverOverride = null))
        }
    }

    fun selectScanner(scanner: DiscoveredScanner) {
        pipeline.selectScanner(scanner.id)
    }

    fun requestUsbPermission(printer: DiscoveredPrinter) {
        pipeline.requestUsbPermission(printer)
    }

    fun requestDocCameraPermission(camera: DiscoveredDocCamera): UvcAuthRequestResult {
        val result = pipeline.usbCameraDiscovery.requestPermission(camera.deviceId)
        when (result) {
            UvcAuthRequestResult.MISSING_CAMERA_PERMISSION -> {
                pendingAuthDocCameraId = camera.deviceId
                _requestCameraPermissionTrigger.tryEmit(Unit)
            }
            UvcAuthRequestResult.ALREADY_GRANTED -> {
                postMessage(if (_uiState.value.isEnglish) "USB camera already authorized" else "USB 高拍仪已获得授权")
            }
            UvcAuthRequestResult.DEVICE_NOT_FOUND -> {
                postMessage(if (_uiState.value.isEnglish) "USB doc camera disconnected" else "未找到 USB 高拍仪，请检查 OTG 连接")
            }
            UvcAuthRequestResult.DIALOG_REQUESTED,
            UvcAuthRequestResult.FAILED -> Unit
        }
        return result
    }

    fun onUsbDeviceAttached(device: UsbDevice?) {
        pipeline.refreshAll()
        if (device != null && pipeline.usbCameraDiscovery.isUvcCamera(device)) {
            if (!pipeline.usbCameraDiscovery.hasCameraPermission()) {
                pendingAuthDocCameraId = device.deviceId
                postMessage(
                    if (_uiState.value.isEnglish) {
                        "USB doc camera detected. Grant Camera & USB permission to start."
                    } else {
                        "检测到 USB 高拍仪，请授予相机与 USB 权限后开始预览"
                    }
                )
            }
        }
    }

    fun onAppResumed() {
        pipeline.usbCameraDiscovery.refresh()
        val targetId = pendingAuthDocCameraId
        if (targetId != null && pipeline.usbCameraDiscovery.hasCameraPermission()) {
            pendingAuthDocCameraId = null
            _uiState.update { it.copy(showCameraPermissionSettingsGuide = false) }
            pipeline.usbCameraDiscovery.requestPermission(targetId)
        }
    }

    fun onCameraPermissionResult(granted: Boolean, permanentlyDenied: Boolean) {
        val targetId = pendingAuthDocCameraId
        if (granted) {
            _uiState.update { it.copy(showCameraPermissionSettingsGuide = false) }
            if (targetId != null) {
                pendingAuthDocCameraId = null
                val res = pipeline.usbCameraDiscovery.requestPermission(targetId)
                if (res == UvcAuthRequestResult.DEVICE_NOT_FOUND) {
                    postMessage(if (_uiState.value.isEnglish) "USB doc camera disconnected" else "高拍仪已断开，请重新插拔 OTG")
                }
            } else {
                pipeline.usbCameraDiscovery.refresh()
            }
        } else {
            if (permanentlyDenied) {
                _uiState.update { it.copy(showCameraPermissionSettingsGuide = true) }
            } else {
                pendingAuthDocCameraId = null
            }
            postMessage(
                if (_uiState.value.isEnglish) {
                    "Camera permission is required by Android to authorize USB UVC cameras."
                } else {
                    "Android 系统要求先授予相机权限，才能弹出 USB 高拍仪授权窗"
                }
            )
        }
    }

    fun dismissCameraPermissionSettingsGuide(clearPending: Boolean = true) {
        if (clearPending) {
            pendingAuthDocCameraId = null
        }
        _uiState.update { it.copy(showCameraPermissionSettingsGuide = false) }
    }

    fun probeManualIp(ip: String, onDone: (Boolean, String) -> Unit) {
        if (ip.isBlank()) {
            onDone(false, "请输入打印机 IP 地址")
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isProbingIp = true) }
            val result = pipeline.probeAndAddManualIp(ip)
            _uiState.update { it.copy(isProbingIp = false) }
            result.onSuccess { printer ->
                val msg = "已连接 ${printer.name}（${printer.driverMatch?.selectedDriver?.shortBadge ?: "通用"} 驱动）"
                postMessage(msg)
                onDone(true, msg)
            }.onFailure { err ->
                val msg = err.message ?: "连接失败"
                postMessage(msg)
                onDone(false, msg)
            }
        }
    }

    fun loadUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingDocument = true) }
            val result = pipeline.documentProcessor.loadFromUris(uris)
            result.onSuccess { doc ->
                val oldBmp = _uiState.value.previewBitmap
                _uiState.update {
                    it.copy(
                        loadedDocument = doc,
                        previewPageIndex = 0,
                        isLoadingDocument = false,
                        pageRangeError = null,
                        settings = it.settings.copy(pageRangeText = "")
                    )
                }
                oldBmp?.recycle()
                renderPreview(doc, 0, _uiState.value.settings.colorMode)
            }.onFailure { err ->
                _uiState.update { it.copy(isLoadingDocument = false) }
                postMessage("打开文档失败：${err.message}")
            }
        }
    }

    fun openTestPage() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingDocument = true) }
            val result = pipeline.documentProcessor.generateTestPagePdf(selectedPrinter.value)
            result.onSuccess { doc ->
                val oldBmp = _uiState.value.previewBitmap
                _uiState.update {
                    it.copy(
                        loadedDocument = doc,
                        previewPageIndex = 0,
                        isLoadingDocument = false,
                        pageRangeError = null,
                        settings = it.settings.copy(pageRangeText = "")
                    )
                }
                oldBmp?.recycle()
                renderPreview(doc, 0, _uiState.value.settings.colorMode)
            }.onFailure { err ->
                _uiState.update { it.copy(isLoadingDocument = false) }
                postMessage("生成测试页失败：${err.message}")
            }
        }
    }

    fun closeDocument() {
        val oldBmp = _uiState.value.previewBitmap
        _uiState.update {
            it.copy(
                loadedDocument = null,
                previewBitmap = null,
                previewPageIndex = 0,
                pageRangeError = null
            )
        }
        oldBmp?.recycle()
    }

    fun setPreviewPage(pageIndex: Int) {
        val doc = _uiState.value.loadedDocument ?: return
        val clamped = pageIndex.coerceIn(0, (doc.pageCount - 1).coerceAtLeast(0))
        _uiState.update { it.copy(previewPageIndex = clamped) }
        renderPreview(doc, clamped, _uiState.value.settings.colorMode)
    }

    fun updateSettings(transform: (PrintSettings) -> PrintSettings) {
        val prevColor = _uiState.value.settings.colorMode
        val updated = transform(_uiState.value.settings)
        val doc = _uiState.value.loadedDocument
        val rangeError = if (doc != null) {
            PageRangeParser.parse(updated.pageRangeText, doc.pageCount).exceptionOrNull()?.message
        } else null

        _uiState.update {
            it.copy(settings = updated, pageRangeError = rangeError)
        }

        if (doc != null && updated.colorMode != prevColor) {
            renderPreview(doc, _uiState.value.previewPageIndex, updated.colorMode)
        }
    }

    fun startPrint(onFinished: (Boolean) -> Unit = {}) {
        val doc = _uiState.value.loadedDocument
        val printer = selectedPrinter.value
        if (doc == null) {
            postMessage("请先选择要打印的文档")
            onFinished(false)
            return
        }
        if (printer == null) {
            postMessage("请先连接 Wi-Fi 或 USB 打印机")
            onFinished(false)
            return
        }
        val validation = PageRangeParser.parse(_uiState.value.settings.pageRangeText, doc.pageCount)
        if (validation.isFailure) {
            _uiState.update { it.copy(pageRangeError = validation.exceptionOrNull()?.message) }
            postMessage(validation.exceptionOrNull()?.message ?: "页码范围格式有误")
            onFinished(false)
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isPrinting = true) }
            val result = pipeline.executePrintJob(doc, printer, _uiState.value.settings)
            _uiState.update { it.copy(isPrinting = false) }
            result.onSuccess { record ->
                postMessage(record.detailMessage)
                onFinished(true)
            }.onFailure { err ->
                postMessage("打印失败：${err.message}")
                onFinished(false)
            }
        }
    }

    fun cancelJob(record: PrintJobRecord) {
        viewModelScope.launch {
            pipeline.cancelRemoteJob(record)
                .onSuccess { postMessage("已取消远程打印任务") }
                .onFailure { postMessage(it.message ?: "取消失败") }
        }
    }

    // ==================== Scan Workflow ====================

    fun updateScanSettings(transform: (ScanSettings) -> ScanSettings) {
        _uiState.update { it.copy(scanSettings = transform(it.scanSettings)) }
    }

    fun createCameraCaptureTarget(): Pair<File, Uri> {
        return pipeline.scanDocumentExporter.createCameraCaptureFile()
    }

    fun onCameraPageCaptured(imageFile: File) {
        if (!imageFile.exists() || imageFile.length() == 0L) return
        viewModelScope.launch {
            val basePage = ScannedPage(originalFile = imageFile, displayFile = imageFile)
            // Add immediately so the user transitions right into ScanReviewScreen with a progress bar
            _uiState.update { st ->
                val updated = st.scannedPages + basePage
                st.copy(
                    scannedPages = updated,
                    activeScanPageIndex = updated.lastIndex,
                    isProcessingScanPage = true
                )
            }
            val autoCrop = _uiState.value.scanSettings.autoCropAndDeskew
            val enhance = _uiState.value.scanSettings.enhanceDocument
            val detectedQuad = if (autoCrop) {
                pipeline.scanDocumentExporter.detectDocumentQuad(imageFile)
            } else null

            val processed = pipeline.scanDocumentExporter.processPage(
                page = basePage,
                newRotationDeg = 0,
                enhance = enhance,
                cropQuad = detectedQuad,
                autoDetectedQuad = detectedQuad
            )
            _uiState.update { curr ->
                curr.copy(
                    scannedPages = curr.scannedPages.map { if (it.id == basePage.id) processed else it },
                    isProcessingScanPage = false
                )
            }
            if (autoCrop && detectedQuad != null) {
                postMessage(
                    if (_uiState.value.isEnglish) "Auto-cropped & straightened. Tap Crop to fine-tune."
                    else "已自动识别边界并透视矫正，可点「矫正裁剪」微调四角"
                )
            }
        }
    }

    fun startHardwareScan() {
        val scanner = selectedScanner.value
        if (scanner == null) {
            postMessage(if (_uiState.value.isEnglish) "No eSCL scanner connected" else "未检测到支持扫描的多功能一体机，可使用高拍仪或手机拍照扫描")
            return
        }
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isScanningDocument = true,
                    scanProgressText = if (it.isEnglish) "Connecting to scanner..." else "正在连接扫描仪..."
                )
            }
            val result = pipeline.performHardwareScan(scanner, _uiState.value.scanSettings) { msg ->
                _uiState.update { it.copy(scanProgressText = msg) }
            }
            _uiState.update { it.copy(isScanningDocument = false, scanProgressText = "") }
            result.onSuccess { files ->
                val newPages = files.map { f -> ScannedPage(originalFile = f, displayFile = f) }
                _uiState.update { st ->
                    val merged = st.scannedPages + newPages
                    st.copy(
                        scannedPages = merged,
                        activeScanPageIndex = (merged.size - newPages.size).coerceAtLeast(0)
                    )
                }
                postMessage(if (_uiState.value.isEnglish) "Scanned ${newPages.size} page(s)" else "成功扫描 ${newPages.size} 页")
            }.onFailure { err ->
                postMessage("扫描失败：${err.message}")
            }
        }
    }

    // ==================== USB UVC 高拍仪 Workflow ====================

    private fun buildDocCameraPrefKey(usbDevice: UsbDevice): String {
        return String.format(Locale.US, "%04x_%04x", usbDevice.vendorId, usbDevice.productId)
    }

    private fun resolveInitialDocCameraRotation(
        prefKey: String,
        chosenFrame: UvcDescriptorParser.UvcFrameOption?
    ): Int {
        val deviceKey = "rot_$prefKey"
        if (docCameraPrefs.contains(deviceKey)) {
            return ((docCameraPrefs.getInt(deviceKey, 0) % 360) + 360) % 360
        }
        if (docCameraPrefs.contains("rot_global")) {
            return ((docCameraPrefs.getInt("rot_global", 0) % 360) + 360) % 360
        }
        // Default: landscape UVC doc cameras (e.g. 3264x2448 / 1920x1080) shooting vertical A4 need 270° CW (90° CCW)
        return if (chosenFrame != null && chosenFrame.width > chosenFrame.height) 270 else 0
    }

    private fun resolvePreferredDocCameraFrame(
        prefKey: String,
        supportedResolutions: List<UvcDescriptorParser.UvcFrameOption>
    ): UvcDescriptorParser.UvcFrameOption? {
        val savedRes = docCameraPrefs.getString("res_$prefKey", null)
            ?: docCameraPrefs.getString("res_global", null)
        if (!savedRes.isNullOrBlank()) {
            supportedResolutions.firstOrNull { "${it.width}x${it.height}" == savedRes }?.let { return it }
        }
        // Prefer full-sensor 4:3 resolutions (avoids 16:9 FOV crop clipping A4 left/right margins)
        val fourByThree = supportedResolutions.filter { f ->
            val ratio = f.width.toFloat() / f.height.toFloat()
            ratio in 1.25f..1.42f
        }
        val balanced43 = fourByThree
            .filter { it.width in 1600..2592 }
            .maxByOrNull { it.pixels }
        if (balanced43 != null) return balanced43
        fourByThree.maxByOrNull { it.pixels }?.let { return it }

        return supportedResolutions
            .filter { it.width in 1280..1920 && it.height in 720..1080 }
            .maxByOrNull { it.pixels }
            ?: supportedResolutions
                .filter { it.width in 1280..2592 }
                .maxByOrNull { it.pixels }
            ?: supportedResolutions.firstOrNull()
    }

    fun openDocCamera(desiredFrame: UvcDescriptorParser.UvcFrameOption? = null) {
        val cam = docCameras.value.firstOrNull()
        if (cam == null) {
            postMessage(
                if (_uiState.value.isEnglish) "No USB UVC document camera detected. Plug it in via OTG."
                else "未检测到 USB 高拍仪，请通过 OTG 转接头插入高拍仪并开启电源"
            )
            return
        }
        if (!cam.hasPermission) {
            val res = requestDocCameraPermission(cam)
            if (res == UvcAuthRequestResult.DIALOG_REQUESTED) {
                postMessage(if (_uiState.value.isEnglish) "Please allow USB camera permission" else "请在系统弹窗中允许访问 USB 高拍仪")
            }
            return
        }
        val usbDevice = pipeline.usbCameraDiscovery.findDevice(cam.deviceId)
        if (usbDevice == null) {
            postMessage("USB 高拍仪已断开")
            return
        }

        val prefKey = buildDocCameraPrefKey(usbDevice)
        activeDocCameraPrefKey = prefKey

        val chosenFrame = desiredFrame ?: resolvePreferredDocCameraFrame(prefKey, cam.supportedResolutions)
        val initialRotation = resolveInitialDocCameraRotation(prefKey, chosenFrame)

        docCameraDecodeJob?.cancel()
        docCameraFrameChannel?.close()

        val frameChannel = Channel<ByteArray>(Channel.CONFLATED)
        docCameraFrameChannel = frameChannel

        _uiState.update {
            it.copy(
                isDocCameraOpen = true,
                docCameraActiveFrame = chosenFrame,
                docCameraActualSize = null,
                docCameraRotationDeg = initialRotation,
                docCameraError = null,
                docCameraHealthWarning = null,
                docCameraDiagnostics = null,
                docCameraFps = 0
            )
        }

        fpsCounter = 0
        lastFpsWindowMs = System.currentTimeMillis()

        docCameraDecodeJob = viewModelScope.launch(Dispatchers.Default) {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            for (jpegBytes in frameChannel) {
                if (!isActive) break
                val decoded = runCatching {
                    BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
                }.getOrNull() ?: continue

                fpsCounter++
                val now = System.currentTimeMillis()
                var fpsOut = _uiState.value.docCameraFps
                if (now - lastFpsWindowMs >= 1000L) {
                    fpsOut = fpsCounter
                    fpsCounter = 0
                    lastFpsWindowMs = now
                }
                _uiState.update { st ->
                    st.copy(
                        docCameraPreviewBitmap = decoded,
                        docCameraActualSize = decoded.width to decoded.height,
                        docCameraError = null,
                        docCameraFps = fpsOut
                    )
                }
            }
        }

        pipeline.uvcCameraEngine.startStreaming(
            device = usbDevice,
            desiredFrame = chosenFrame,
            onFrame = { jpegBytes ->
                frameChannel.trySend(jpegBytes)
            },
            onError = { msg ->
                _uiState.update { it.copy(docCameraError = msg) }
            },
            onHealthWarning = { warning ->
                _uiState.update { it.copy(docCameraHealthWarning = warning) }
            },
            onDiagnostics = { diag ->
                _uiState.update { it.copy(docCameraDiagnostics = diag) }
            }
        )
    }

    fun switchDocCameraResolution(frame: UvcDescriptorParser.UvcFrameOption) {
        val resValue = "${frame.width}x${frame.height}"
        docCameraPrefs.edit().apply {
            activeDocCameraPrefKey?.let { putString("res_$it", resValue) }
            putString("res_global", resValue)
        }.apply()
        openDocCamera(desiredFrame = frame)
    }

    fun rotateDocCameraPreview() {
        val nextRot = (_uiState.value.docCameraRotationDeg + 90) % 360
        _uiState.update { it.copy(docCameraRotationDeg = nextRot) }
        docCameraPrefs.edit().apply {
            activeDocCameraPrefKey?.let { putInt("rot_$it", nextRot) }
            putInt("rot_global", nextRot)
        }.apply()
    }

    fun captureDocCameraShot() {
        val jpegBytes = pipeline.uvcCameraEngine.latestJpegFrame()
        if (jpegBytes == null || jpegBytes.size < 256) {
            postMessage(if (_uiState.value.isEnglish) "Waiting for camera frame..." else "正在等待高拍仪画面就绪...")
            return
        }
        viewModelScope.launch {
            val savedFile = withContext(Dispatchers.IO) {
                val (file, _) = pipeline.scanDocumentExporter.createCameraCaptureFile()
                FileOutputStream(file).use { it.write(jpegBytes) }
                file
            }
            val rot = _uiState.value.docCameraRotationDeg
            val autoCrop = _uiState.value.scanSettings.autoCropAndDeskew
            val enhance = _uiState.value.scanSettings.enhanceDocument
            val basePage = ScannedPage(originalFile = savedFile, displayFile = savedFile)
            val detectedQuad = if (autoCrop) {
                pipeline.scanDocumentExporter.detectDocumentQuad(savedFile)
            } else null
            val processed = pipeline.scanDocumentExporter.processPage(
                page = basePage,
                newRotationDeg = rot,
                enhance = enhance,
                cropQuad = detectedQuad,
                autoDetectedQuad = detectedQuad
            )

            _uiState.update { st ->
                val updated = st.scannedPages + processed
                st.copy(
                    scannedPages = updated,
                    activeScanPageIndex = updated.lastIndex
                )
            }
            postMessage(
                if (_uiState.value.isEnglish) {
                    if (detectedQuad != null) "Captured & auto-rectified page ${_uiState.value.scannedPages.size}"
                    else "Captured page ${_uiState.value.scannedPages.size}"
                } else {
                    if (detectedQuad != null) "已抓拍并自动矫正第 ${_uiState.value.scannedPages.size} 页"
                    else "已抓拍第 ${_uiState.value.scannedPages.size} 页"
                }
            )
        }
    }

    fun closeDocCamera() {
        docCameraDecodeJob?.cancel()
        docCameraDecodeJob = null
        docCameraFrameChannel?.close()
        docCameraFrameChannel = null
        pipeline.uvcCameraEngine.stopStreaming()
        _uiState.update {
            it.copy(
                isDocCameraOpen = false,
                docCameraPreviewBitmap = null,
                docCameraActualSize = null,
                docCameraError = null,
                docCameraHealthWarning = null,
                docCameraDiagnostics = null,
                docCameraFps = 0
            )
        }
    }

    // ==================== Offline OCR Workflow ====================

    fun runOcrOnScannedPages() {
        val pages = _uiState.value.scannedPages
        if (pages.isEmpty()) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isRunningOcr = true,
                    ocrProgressText = if (it.isEnglish) "Running offline OCR..." else "正在离线识别文字..."
                )
            }
            val res = pipeline.offlineOcrEngine.recognizePages(pages) { done, total ->
                _uiState.update {
                    it.copy(
                        ocrProgressText = if (it.isEnglish) "Recognizing page $done/$total..." else "正在识别第 $done/$total 页..."
                    )
                }
            }
            _uiState.update { it.copy(isRunningOcr = false, ocrProgressText = "") }
            res.onSuccess { list ->
                val mergedText = if (list.size == 1) {
                    list.first().fullText
                } else {
                    list.joinToString("\n\n") { pageRes ->
                        "--- 第 ${pageRes.pageIndex + 1} 页 ---\n${pageRes.fullText}"
                    }
                }
                if (mergedText.isBlank()) {
                    postMessage(if (_uiState.value.isEnglish) "No text detected on page" else "未识别到清晰文字，可尝试开启「文档增强」后重试")
                } else {
                    _uiState.update {
                        it.copy(
                            ocrResults = list,
                            ocrEditableText = mergedText,
                            showOcrResultScreen = true
                        )
                    }
                }
            }.onFailure { err ->
                postMessage("OCR 识别失败：${err.message}")
            }
        }
    }

    fun runOcrOnPickedImage(uri: Uri) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isRunningOcr = true,
                    ocrProgressText = if (it.isEnglish) "Loading image for OCR..." else "正在加载图片并进行离线识别..."
                )
            }
            val copiedFile = withContext(Dispatchers.IO) {
                runCatching {
                    val (file, _) = pipeline.scanDocumentExporter.createCameraCaptureFile()
                    getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(file).use { output -> input.copyTo(output) }
                    }
                    file
                }.getOrNull()
            }
            if (copiedFile == null || !copiedFile.exists()) {
                _uiState.update { it.copy(isRunningOcr = false, ocrProgressText = "") }
                postMessage("无法读取所选图片")
                return@launch
            }
            val page = ScannedPage(originalFile = copiedFile, displayFile = copiedFile)
            _uiState.update { it.copy(scannedPages = listOf(page), activeScanPageIndex = 0) }
            runOcrOnScannedPages()
        }
    }

    fun updateOcrText(newText: String) {
        _uiState.update { it.copy(ocrEditableText = newText) }
    }

    fun closeOcrResultScreen() {
        _uiState.update { it.copy(showOcrResultScreen = false) }
    }

    fun exportOcrAsTxt() {
        val txt = _uiState.value.ocrEditableText
        viewModelScope.launch {
            _uiState.update { it.copy(isExportingScan = true) }
            val res = pipeline.ocrDocumentExporter.exportTxt(txt)
            _uiState.update { it.copy(isExportingScan = false) }
            res.onSuccess { postMessage(it) }.onFailure { postMessage("导出失败：${it.message}") }
        }
    }

    fun exportOcrAsDocx() {
        val txt = _uiState.value.ocrEditableText
        viewModelScope.launch {
            _uiState.update { it.copy(isExportingScan = true) }
            val res = pipeline.ocrDocumentExporter.exportDocx(txt)
            _uiState.update { it.copy(isExportingScan = false) }
            res.onSuccess { postMessage(it) }.onFailure { postMessage("导出 Word 失败：${it.message}") }
        }
    }

    fun exportOcrAsSearchablePdf() {
        val pages = _uiState.value.scannedPages
        val results = _uiState.value.ocrResults
        viewModelScope.launch {
            _uiState.update { it.copy(isExportingScan = true) }
            val res = pipeline.ocrDocumentExporter.exportSearchablePdf(pages, results)
            _uiState.update { it.copy(isExportingScan = false) }
            res.onSuccess { postMessage(it) }.onFailure { postMessage("导出双层 PDF 失败：${it.message}") }
        }
    }

    fun printOcrTextCleanA4() {
        val txt = _uiState.value.ocrEditableText.trim()
        if (txt.isEmpty()) {
            postMessage("没有可打印的文字内容")
            return
        }
        viewModelScope.launch {
            val doc = withContext(Dispatchers.IO) {
                pipeline.documentProcessor.renderPlainTextToPdf(
                    text = txt,
                    title = "OCR 识别文稿.pdf",
                    sourceType = "OCR 文稿"
                )
            }
            val oldBmp = _uiState.value.previewBitmap
            _uiState.update {
                it.copy(
                    showOcrResultScreen = false,
                    scannedPages = emptyList(),
                    loadedDocument = doc,
                    previewPageIndex = 0,
                    pageRangeError = null,
                    settings = it.settings.copy(pageRangeText = "")
                )
            }
            oldBmp?.recycle()
            renderPreview(doc, 0, _uiState.value.settings.colorMode)
        }
    }

    // ==================== Scan Page Editing & Export ====================

    fun selectScanPage(index: Int) {
        _uiState.update { st ->
            if (st.scannedPages.isEmpty()) st
            else st.copy(activeScanPageIndex = index.coerceIn(0, st.scannedPages.lastIndex))
        }
    }

    fun openCropEditorForActivePage() {
        val st = _uiState.value
        val page = st.scannedPages.getOrNull(st.activeScanPageIndex) ?: return
        _uiState.update { it.copy(editingCropPageId = page.id) }
    }

    fun closeCropEditor() {
        _uiState.update { it.copy(editingCropPageId = null) }
    }

    fun applyCropQuadToEditingPage(quad: DocumentQuad?) {
        val st = _uiState.value
        val targetId = st.editingCropPageId ?: return
        val page = st.scannedPages.firstOrNull { it.id == targetId } ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isProcessingScanPage = true) }
            val updated = pipeline.scanDocumentExporter.processPage(
                page = page,
                newRotationDeg = page.rotationDeg,
                enhance = page.enhanced,
                cropQuad = quad,
                autoDetectedQuad = page.autoDetectedQuad ?: quad
            )
            _uiState.update { curr ->
                curr.copy(
                    scannedPages = curr.scannedPages.map { if (it.id == page.id) updated else it },
                    editingCropPageId = null,
                    isProcessingScanPage = false
                )
            }
            postMessage(
                if (_uiState.value.isEnglish) {
                    if (quad != null) "Perspective crop applied" else "Restored full photo"
                } else {
                    if (quad != null) "已完成透视矫正与裁剪" else "已恢复完整原图"
                }
            )
        }
    }

    fun rotateActiveScanPage() {
        val st = _uiState.value
        val page = st.scannedPages.getOrNull(st.activeScanPageIndex) ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isProcessingScanPage = true) }
            val updated = pipeline.scanDocumentExporter.processPage(
                page = page,
                newRotationDeg = page.rotationDeg + 90,
                enhance = page.enhanced,
                cropQuad = page.cropQuad,
                autoDetectedQuad = page.autoDetectedQuad
            )
            _uiState.update { curr ->
                curr.copy(
                    scannedPages = curr.scannedPages.map { if (it.id == page.id) updated else it },
                    isProcessingScanPage = false
                )
            }
        }
    }

    fun toggleEnhanceActiveScanPage() {
        val st = _uiState.value
        val page = st.scannedPages.getOrNull(st.activeScanPageIndex) ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isProcessingScanPage = true) }
            val updated = pipeline.scanDocumentExporter.processPage(
                page = page,
                newRotationDeg = page.rotationDeg,
                enhance = !page.enhanced,
                cropQuad = page.cropQuad,
                autoDetectedQuad = page.autoDetectedQuad
            )
            _uiState.update { curr ->
                curr.copy(
                    scannedPages = curr.scannedPages.map { if (it.id == page.id) updated else it },
                    isProcessingScanPage = false
                )
            }
        }
    }

    fun deleteActiveScanPage() {
        _uiState.update { st ->
            if (st.scannedPages.isEmpty()) return@update st
            val idx = st.activeScanPageIndex.coerceIn(0, st.scannedPages.lastIndex)
            val remaining = st.scannedPages.toMutableList().apply { removeAt(idx) }
            st.copy(
                scannedPages = remaining,
                activeScanPageIndex = idx.coerceAtMost((remaining.size - 1).coerceAtLeast(0))
            )
        }
    }

    fun closeScanReview() {
        _uiState.update {
            it.copy(
                scannedPages = emptyList(),
                activeScanPageIndex = 0,
                editingCropPageId = null,
                isProcessingScanPage = false,
                ocrResults = emptyList(),
                showOcrResultScreen = false
            )
        }
    }

    fun exportScannedDocument(format: ScanOutputFormat) {
        val pages = _uiState.value.scannedPages
        if (pages.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isExportingScan = true) }
            val res = pipeline.scanDocumentExporter.exportToDevice(pages, format)
            _uiState.update { it.copy(isExportingScan = false) }
            res.onSuccess { msg -> postMessage(msg) }
                .onFailure { err -> postMessage("保存失败：${err.message}") }
        }
    }

    fun prepareShareScannedFile(format: ScanOutputFormat, onReady: (Uri, String) -> Unit) {
        val pages = _uiState.value.scannedPages
        if (pages.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isExportingScan = true) }
            val result = if (format == ScanOutputFormat.PDF || pages.size > 1) {
                pipeline.scanDocumentExporter.buildMergedPdf(pages).map { it to "application/pdf" }
            } else {
                Result.success(pages.first().displayFile to "image/jpeg")
            }
            _uiState.update { it.copy(isExportingScan = false) }
            result.onSuccess { (file, mime) ->
                val uri = pipeline.scanDocumentExporter.getShareUri(file)
                onReady(uri, mime)
            }.onFailure { err ->
                postMessage("准备分享文件失败：${err.message}")
            }
        }
    }

    fun printScannedPagesDirectly() {
        val pages = _uiState.value.scannedPages
        if (pages.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isExportingScan = true) }
            val res = pipeline.scanDocumentExporter.buildMergedPdf(pages)
            _uiState.update { it.copy(isExportingScan = false) }
            res.onSuccess { pdfFile ->
                val loaded = LoadedDocument(
                    title = pdfFile.name,
                    sourceType = "扫描文档",
                    pdfFile = pdfFile,
                    pageCount = pages.size,
                    fileSizeBytes = pdfFile.length()
                )
                val oldBmp = _uiState.value.previewBitmap
                _uiState.update {
                    it.copy(
                        scannedPages = emptyList(),
                        activeScanPageIndex = 0,
                        loadedDocument = loaded,
                        previewPageIndex = 0,
                        pageRangeError = null,
                        settings = it.settings.copy(pageRangeText = "")
                    )
                }
                oldBmp?.recycle()
                renderPreview(loaded, 0, _uiState.value.settings.colorMode)
            }.onFailure { err ->
                postMessage("生成扫描打印件失败：${err.message}")
            }
        }
    }

    fun clearMessage() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    fun notifyMessage(msg: String) {
        postMessage(msg)
    }

    private fun postMessage(msg: String) {
        _uiState.update { it.copy(toastMessage = msg) }
    }

    private fun renderPreview(doc: LoadedDocument, pageIndex: Int, colorMode: ColorMode) {
        viewModelScope.launch {
            val bmp = pipeline.documentProcessor.renderPreviewPage(
                pdfFile = doc.pdfFile,
                pageIndex = pageIndex,
                maxWidthPx = 960,
                colorMode = colorMode
            )
            val prev = _uiState.value.previewBitmap
            _uiState.update { it.copy(previewBitmap = bmp) }
            if (prev != null && prev !== bmp) {
                prev.recycle()
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        docCameraDecodeJob?.cancel()
        docCameraFrameChannel?.close()
        pipeline.uvcCameraEngine.stopStreaming()
        _uiState.value.previewBitmap?.recycle()
    }
}
