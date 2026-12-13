package com.smartprint.app

import android.content.Context
import android.graphics.Bitmap
import android.hardware.usb.UsbManager
import com.smartprint.app.discovery.UsbPrinterDiscovery
import com.smartprint.app.discovery.WifiPrinterDiscovery
import com.smartprint.app.document.DocumentProcessor
import com.smartprint.app.document.LoadedDocument
import com.smartprint.app.driver.DriverSelectionEngine
import com.smartprint.app.driver.encoder.PclRasterEncoder
import com.smartprint.app.driver.encoder.PclmEncoder
import com.smartprint.app.driver.encoder.PwgRasterEncoder
import com.smartprint.app.driver.encoder.UrfEncoder
import com.smartprint.app.model.ColorMode
import com.smartprint.app.model.ConnectionType
import com.smartprint.app.model.DiscoveredPrinter
import com.smartprint.app.model.DiscoveredScanner
import com.smartprint.app.model.DriverLanguage
import com.smartprint.app.model.PrintJobRecord
import com.smartprint.app.model.PrintJobStatus
import com.smartprint.app.model.PrintSettings
import com.smartprint.app.model.ScanSettings
import com.smartprint.app.ocr.OcrDocumentExporter
import com.smartprint.app.ocr.OfflineOcrEngine
import com.smartprint.app.protocol.ipp.IppClient
import com.smartprint.app.scanner.DiscoveredDocCamera
import com.smartprint.app.scanner.EsclScannerClient
import com.smartprint.app.scanner.ScanDocumentExporter
import com.smartprint.app.scanner.ScannerDiscovery
import com.smartprint.app.scanner.UsbCameraDiscovery
import com.smartprint.app.scanner.UvcCameraEngine
import com.smartprint.app.transport.RawTcpTransport
import com.smartprint.app.transport.UsbDeviceTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Central orchestrator shared between the app UI and Android system SmartPrintService.
 * Coordinates Wi-Fi & USB discovery, automatic driver adaptation, payload encoding, and job dispatch.
 */
class PrintPipelineManager(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val ippClient = IppClient()
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    val usbTransport = UsbDeviceTransport(usbManager)
    val wifiDiscovery = WifiPrinterDiscovery(appContext, ippClient)
    val usbDiscovery = UsbPrinterDiscovery(appContext, usbTransport)
    val documentProcessor = DocumentProcessor(appContext)
    val esclScannerClient = EsclScannerClient(usbTransport)
    val scannerDiscovery = ScannerDiscovery(appContext, esclScannerClient)
    val scanDocumentExporter = ScanDocumentExporter(appContext)
    val uvcCameraEngine = UvcCameraEngine(usbManager)
    val usbCameraDiscovery = UsbCameraDiscovery(appContext, uvcCameraEngine)
    val offlineOcrEngine = OfflineOcrEngine()
    val ocrDocumentExporter = OcrDocumentExporter(appContext)

    val docCameras: StateFlow<List<DiscoveredDocCamera>> = usbCameraDiscovery.cameras

    val allPrinters: StateFlow<List<DiscoveredPrinter>> = combine(
        usbDiscovery.printers,
        wifiDiscovery.printers
    ) { usbList, wifiList ->
        // Show USB printers first (direct cable), then Wi-Fi printers
        usbList + wifiList
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val allScanners: StateFlow<List<DiscoveredScanner>> = scannerDiscovery.scanners

    val isWifiScanning: StateFlow<Boolean> = wifiDiscovery.isScanning

    private val _selectedPrinterId = MutableStateFlow<String?>(null)
    val selectedPrinter: StateFlow<DiscoveredPrinter?> = combine(
        allPrinters,
        _selectedPrinterId
    ) { printers, selectedId ->
        printers.firstOrNull { it.id == selectedId } ?: printers.firstOrNull()
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private val _selectedScannerId = MutableStateFlow<String?>(null)
    val selectedScanner: StateFlow<DiscoveredScanner?> = combine(
        allScanners,
        _selectedScannerId
    ) { scanners, selectedId ->
        scanners.firstOrNull { it.id == selectedId } ?: scanners.firstOrNull()
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private val _jobHistory = MutableStateFlow<List<PrintJobRecord>>(emptyList())
    val jobHistory: StateFlow<List<PrintJobRecord>> = _jobHistory.asStateFlow()

    init {
        // Automatically probe discovered Wi-Fi & USB printers for eSCL AirScan capabilities
        scope.launch {
            allPrinters.collect { printers ->
                val activeUsbIds = mutableSetOf<Int>()
                printers.forEach { p ->
                    val host = p.host
                    if (!host.isNullOrBlank()) {
                        scannerDiscovery.probeHostForEscl(host, p.name)
                    }
                    val devId = p.usbDeviceId
                    if (devId != null) {
                        activeUsbIds.add(devId)
                        if (p.hasUsbPermission) {
                            usbDiscovery.findUsbDeviceById(devId)?.let { usbDev ->
                                scannerDiscovery.probeUsbDeviceForEscl(usbDev, true)
                            }
                        }
                    }
                }
                scannerDiscovery.removeDisconnectedUsbScanners(activeUsbIds)
            }
        }
    }

    fun startDiscovery() {
        usbDiscovery.startListening()
        usbCameraDiscovery.startListening()
        wifiDiscovery.startDiscovery()
        scannerDiscovery.startDiscovery()
    }

    fun stopDiscovery() {
        wifiDiscovery.stopDiscovery()
        scannerDiscovery.stopDiscovery()
    }

    fun refreshAll() {
        usbDiscovery.refresh()
        usbCameraDiscovery.refresh()
        wifiDiscovery.startDiscovery()
        scannerDiscovery.startDiscovery()
    }

    fun selectPrinter(printerId: String) {
        _selectedPrinterId.value = printerId
    }

    fun selectScanner(scannerId: String) {
        _selectedScannerId.value = scannerId
    }

    fun requestUsbPermission(printer: DiscoveredPrinter) {
        val devId = printer.usbDeviceId ?: return
        usbDiscovery.requestPermission(devId)
    }

    suspend fun probeAndAddManualIp(ipInput: String): Result<DiscoveredPrinter> {
        val res = wifiDiscovery.probeManualIp(ipInput)
        res.onSuccess {
            selectPrinter(it.id)
            it.host?.let { h -> scannerDiscovery.probeHostForEscl(h, it.name) }
        }
        return res
    }

    suspend fun performHardwareScan(
        scanner: DiscoveredScanner,
        settings: ScanSettings,
        onProgress: (String) -> Unit
    ): Result<List<File>> {
        val scanDir = File(appContext.cacheDir, "smartprint_scans").apply { mkdirs() }
        val usbDev = scanner.usbDeviceId?.let { usbDiscovery.findUsbDeviceById(it) }
        return esclScannerClient.scanPages(
            scanner = scanner,
            usbDevice = usbDev,
            settings = settings,
            outputDir = scanDir,
            onProgress = onProgress
        )
    }

    /**
     * Executes a complete document print job end-to-end:
     * 1. Selects optimal driver (or user override)
     * 2. Encodes document in the selected PDL (PDF / PCLm / PWG Raster / URF / PCL5e / JPEG)
     * 3. Dispatches over Wi-Fi (IPP/IPPS/RAW 9100) or USB (IPP-over-USB / Raw Bulk)
     */
    suspend fun executePrintJob(
        document: LoadedDocument,
        printer: DiscoveredPrinter,
        settings: PrintSettings
    ): Result<PrintJobRecord> = withContext(Dispatchers.IO) {
        val effectiveDriver = resolveEffectiveDriver(printer, settings)
        val initialJob = PrintJobRecord(
            documentName = document.title,
            printerId = printer.id,
            printerName = printer.name,
            driverUsed = effectiveDriver,
            pageCount = document.pageCount,
            copies = settings.copies,
            status = PrintJobStatus.PREPARING,
            progress = 0.05f,
            detailMessage = "正在使用「${effectiveDriver.displayName}」准备文档..."
        )
        upsertJob(initialJob)

        val tempFiles = mutableListOf<File>()
        try {
            // Ensure USB permission if USB printer
            if (printer.connectionType == ConnectionType.USB_IPP || printer.connectionType == ConnectionType.USB_RAW) {
                val devId = printer.usbDeviceId ?: throw IOException("USB 打印机设备 ID 无效")
                val usbDev = usbDiscovery.findUsbDeviceById(devId)
                    ?: throw IOException("USB 打印机已断开，请重新插拔 OTG 数据线")
                if (!usbManager.hasPermission(usbDev)) {
                    usbDiscovery.requestPermission(devId)
                    throw IOException("请先在系统弹窗中允许访问 USB 打印机，然后重试打印")
                }
            }

            // Pick target DPI supported by the printer
            val desiredDpi = settings.quality.preferredDpi
            val supportedDpis = printer.capabilities.supportedDpis.ifEmpty { listOf(300) }
            val targetDpi = supportedDpis.minByOrNull { kotlin.math.abs(it - desiredDpi) }
                ?.coerceIn(150, 600) ?: 300

            val useColor = settings.colorMode == ColorMode.COLOR && printer.capabilities.supportsColor
            // Only suppress duplex if IPP explicitly confirmed the printer only supports one-sided.
            // For USB RAW / TCP 9100 printers (where hardware duplex can't be queried via IPP), always honor user's choice!
            val effectiveDuplex = if (printer.capabilities.duplexCapabilityKnown && !printer.capabilities.supportsDuplex) {
                com.smartprint.app.model.DuplexMode.ONE_SIDED
            } else {
                settings.duplexMode
            }

            // Step 1: Encode payload according to matched driver
            val (payloadFile, mimeFormat, sheetCount) = encodePayload(
                document = document,
                driver = effectiveDriver,
                settings = settings,
                targetDpi = targetDpi,
                useColor = useColor,
                duplexMode = effectiveDuplex,
                tempFiles = tempFiles,
                onEncodeProgress = { frac, msg ->
                    updateJob(initialJob.id) {
                        it.copy(
                            status = PrintJobStatus.PREPARING,
                            progress = 0.05f + frac * 0.45f,
                            detailMessage = msg
                        )
                    }
                }
            )

            updateJob(initialJob.id) {
                it.copy(
                    pageCount = sheetCount,
                    status = PrintJobStatus.SENDING,
                    progress = 0.52f,
                    detailMessage = "正在通过 ${printer.connectionType.label} 发送 (${formatBytes(payloadFile.length())})..."
                )
            }

            // Step 2: Transmit via matching transport
            var remoteJobId: Int? = null
            when (printer.connectionType) {
                ConnectionType.WIFI_IPP, ConnectionType.WIFI_IPPS -> {
                    val ippResp = ippClient.printFile(
                        httpUrl = printer.httpEndpointUrl,
                        ippUri = printer.ippUri,
                        jobName = document.title,
                        documentFormat = mimeFormat,
                        copies = settings.copies,
                        media = settings.paperSize.pwgName,
                        colorMode = if (useColor) "color" else "monochrome",
                        sides = effectiveDuplex.ippValue,
                        printQuality = settings.quality.ippEnum,
                        orientationEnum = if (effectiveDriver == DriverLanguage.PDF) settings.orientation.ippEnum else null,
                        payloadFile = payloadFile,
                        onProgress = { p ->
                            updateJob(initialJob.id) {
                                it.copy(
                                    status = PrintJobStatus.SENDING,
                                    progress = 0.52f + p * 0.43f,
                                    detailMessage = "正在发送数据到打印机 (${(p * 100).toInt()}%)..."
                                )
                            }
                        }
                    ).getOrThrow()
                    remoteJobId = ippResp.findFirstInt("job-id")
                }

                ConnectionType.WIFI_RAW_9100 -> {
                    val host = printer.host ?: throw IOException("打印机 IP 地址无效")
                    val repeatTimes = if (effectiveDriver == DriverLanguage.PCL5E_RASTER) 1 else settings.copies
                    for (copyIdx in 1..repeatTimes) {
                        RawTcpTransport.sendFile(host, printer.port, payloadFile) { p ->
                            val overall = ((copyIdx - 1) + p) / repeatTimes
                            updateJob(initialJob.id) {
                                it.copy(
                                    status = PrintJobStatus.SENDING,
                                    progress = 0.52f + overall * 0.43f,
                                    detailMessage = "正在发送第 $copyIdx/$repeatTimes 份到 ${host}:${printer.port}..."
                                )
                            }
                        }.getOrThrow()
                    }
                }

                ConnectionType.USB_IPP -> {
                    val usbDev = usbDiscovery.findUsbDeviceById(printer.usbDeviceId!!)
                        ?: throw IOException("USB 打印机已断开")
                    val ippResp = usbTransport.printViaIppUsb(
                        device = usbDev,
                        jobName = document.title,
                        documentFormat = mimeFormat,
                        copies = settings.copies,
                        media = settings.paperSize.pwgName,
                        colorMode = if (useColor) "color" else "monochrome",
                        sides = effectiveDuplex.ippValue,
                        printQuality = settings.quality.ippEnum,
                        orientationEnum = if (effectiveDriver == DriverLanguage.PDF) settings.orientation.ippEnum else null,
                        payloadFile = payloadFile,
                        onProgress = { p ->
                            updateJob(initialJob.id) {
                                it.copy(
                                    status = PrintJobStatus.SENDING,
                                    progress = 0.52f + p * 0.43f,
                                    detailMessage = "正在通过 IPP-over-USB 发送 (${(p * 100).toInt()}%)..."
                                )
                            }
                        }
                    ).getOrThrow()
                    remoteJobId = ippResp.findFirstInt("job-id")
                }

                ConnectionType.USB_RAW -> {
                    val usbDev = usbDiscovery.findUsbDeviceById(printer.usbDeviceId!!)
                        ?: throw IOException("USB 打印机已断开")
                    val repeatTimes = if (effectiveDriver == DriverLanguage.PCL5E_RASTER) 1 else settings.copies
                    for (copyIdx in 1..repeatTimes) {
                        usbTransport.sendRawFile(usbDev, payloadFile) { p ->
                            val overall = ((copyIdx - 1) + p) / repeatTimes
                            updateJob(initialJob.id) {
                                it.copy(
                                    status = PrintJobStatus.SENDING,
                                    progress = 0.52f + overall * 0.43f,
                                    detailMessage = "正在通过 USB 直连发送第 $copyIdx/$repeatTimes 份..."
                                )
                            }
                        }.getOrThrow()
                    }
                }
            }

            val completed = initialJob.copy(
                pageCount = sheetCount,
                status = PrintJobStatus.COMPLETED,
                progress = 1f,
                remoteJobId = remoteJobId,
                detailMessage = "已成功发送至「${printer.name}」(${effectiveDriver.shortBadge} 驱动)"
            )
            upsertJob(completed)
            Result.success(completed)
        } catch (e: Exception) {
            val failed = initialJob.copy(
                status = PrintJobStatus.FAILED,
                progress = 0f,
                detailMessage = e.message ?: "打印过程中出现未知错误"
            )
            upsertJob(failed)
            Result.failure(e)
        } finally {
            tempFiles.forEach { runCatching { if (it != document.pdfFile) it.delete() } }
        }
    }

    suspend fun cancelRemoteJob(record: PrintJobRecord): Result<Unit> {
        val printer = allPrinters.value.firstOrNull { it.id == record.printerId }
            ?: return Result.failure(IllegalStateException("找不到对应打印机"))
        val remoteId = record.remoteJobId
            ?: return Result.failure(IllegalStateException("该连接模式不支持远程取消任务"))

        return ippClient.cancelJob(printer.httpEndpointUrl, printer.ippUri, remoteId).onSuccess {
            updateJob(record.id) {
                it.copy(status = PrintJobStatus.CANCELED, detailMessage = "已向打印机发送取消指令")
            }
        }
    }

    private suspend fun encodePayload(
        document: LoadedDocument,
        driver: DriverLanguage,
        settings: PrintSettings,
        targetDpi: Int,
        useColor: Boolean,
        duplexMode: com.smartprint.app.model.DuplexMode,
        tempFiles: MutableList<File>,
        onEncodeProgress: (Float, String) -> Unit
    ): Triple<File, String, Int> {
        val cacheDir = File(appContext.cacheDir, "smartprint_spool").apply { mkdirs() }
        val effectiveDriver = if (driver == DriverLanguage.UNSUPPORTED_GDI) DriverLanguage.PCL5E_RASTER else driver

        if (effectiveDriver == DriverLanguage.PDF) {
            onEncodeProgress(0.4f, "正在整理 PDF 矢量页面...")
            val pdfOut = documentProcessor.buildPrintablePdf(document.pdfFile, settings)
            if (pdfOut != document.pdfFile) tempFiles.add(pdfOut)
            val sheets = documentProcessor.countPdfPages(pdfOut)
            onEncodeProgress(1f, "PDF 矢量文档已就绪 ($sheets 页)")
            return Triple(pdfOut, DriverLanguage.PDF.mimeType, sheets)
        }

        // Rasterize sheets at target DPI for PCLm / PWG / URF / PCL5e / JPEG
        onEncodeProgress(0.15f, "正在按 $targetDpi DPI 渲染文档页面...")
        val sheets = documentProcessor.renderPrintSheets(document.pdfFile, settings, targetDpi)
        if (sheets.isEmpty()) throw IOException("没有可打印的页面")

        val outFile = File(cacheDir, "spool_${System.currentTimeMillis()}_${effectiveDriver.shortBadge}.bin")
        tempFiles.add(outFile)

        try {
            FileOutputStream(outFile).use { fos ->
                when (effectiveDriver) {
                    DriverLanguage.PCLM -> {
                        PclmEncoder.encode(
                            pages = sheets,
                            output = fos,
                            dpi = targetDpi,
                            jpegQuality = if (settings.quality == com.smartprint.app.model.PrintQuality.HIGH) 92 else 85
                        ) { done, total ->
                            onEncodeProgress(0.3f + 0.7f * (done.toFloat() / total), "PCLm 编码第 $done/$total 页...")
                        }
                    }

                    DriverLanguage.PWG_RASTER -> {
                        PwgRasterEncoder.encode(
                            pages = sheets,
                            output = fos,
                            dpi = targetDpi,
                            paperSize = settings.paperSize,
                            color = useColor,
                            duplexMode = duplexMode,
                            quality = settings.quality
                        ) { done, total ->
                            onEncodeProgress(0.3f + 0.7f * (done.toFloat() / total), "PWG 光栅编码第 $done/$total 页...")
                        }
                    }

                    DriverLanguage.URF -> {
                        UrfEncoder.encode(
                            pages = sheets,
                            output = fos,
                            dpi = targetDpi,
                            color = useColor,
                            duplexMode = duplexMode,
                            quality = settings.quality
                        ) { done, total ->
                            onEncodeProgress(0.3f + 0.7f * (done.toFloat() / total), "AirPrint URF 编码第 $done/$total 页...")
                        }
                    }

                    DriverLanguage.PCL5E_RASTER, DriverLanguage.UNSUPPORTED_GDI -> {
                        PclRasterEncoder.encode(
                            pages = sheets,
                            output = fos,
                            dpi = targetDpi.coerceAtMost(300),
                            paperSize = settings.paperSize,
                            copies = settings.copies,
                            duplexMode = duplexMode
                        ) { done, total ->
                            onEncodeProgress(0.3f + 0.7f * (done.toFloat() / total), "PCL 5e 光栅抖动编码第 $done/$total 页...")
                        }
                    }

                    DriverLanguage.JPEG -> {
                        sheets.first().compress(Bitmap.CompressFormat.JPEG, 92, fos)
                        onEncodeProgress(1f, "JPEG 图像编码完成")
                    }

                    DriverLanguage.PDF -> Unit
                }
            }
        } finally {
            sheets.forEach { runCatching { it.recycle() } }
        }

        return Triple(outFile, effectiveDriver.mimeType, sheets.size)
    }

    private fun resolveEffectiveDriver(printer: DiscoveredPrinter, settings: PrintSettings): DriverLanguage {
        if (settings.driverOverride != null) return settings.driverOverride
        return printer.driverMatch?.selectedDriver
            ?: DriverSelectionEngine.match(printer.connectionType, printer.brand, printer.capabilities).selectedDriver
    }

    private fun upsertJob(record: PrintJobRecord) {
        _jobHistory.update { list ->
            val filtered = list.filterNot { it.id == record.id }
            (listOf(record) + filtered).take(30)
        }
    }

    private fun updateJob(id: String, transform: (PrintJobRecord) -> PrintJobRecord) {
        _jobHistory.update { list ->
            list.map { if (it.id == id) transform(it) else it }
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "${bytes} B"
        bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
    }
}
