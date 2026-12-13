package com.smartprint.app.service

import android.print.PrintAttributes
import android.print.PrinterCapabilitiesInfo
import android.print.PrinterId
import android.print.PrinterInfo
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import com.smartprint.app.SmartPrintApp
import com.smartprint.app.document.LoadedDocument
import com.smartprint.app.model.ColorMode
import com.smartprint.app.model.DiscoveredPrinter
import com.smartprint.app.model.DuplexMode
import com.smartprint.app.model.OrientationMode
import com.smartprint.app.model.PaperSize
import com.smartprint.app.model.PrintSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Android System PrintService implementation.
 * Once enabled in Android Settings -> Printing -> 智印助手打印服务,
 * apps like WPS, WeChat, Chrome, and Gallery can directly print to SmartPrint's Wi-Fi & USB printers.
 */
class SmartPrintService : PrintService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val pipeline by lazy {
        (application as SmartPrintApp).printPipelineManager
    }

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession {
        return SmartPrinterDiscoverySession()
    }

    override fun onRequestCancelPrintJob(printJob: PrintJob) {
        printJob.cancel()
    }

    override fun onPrintJobQueued(printJob: PrintJob) {
        if (!printJob.isQueued) return
        printJob.start()

        val targetLocalId = printJob.info.printerId?.localId
        val targetPrinter = pipeline.allPrinters.value.firstOrNull { it.id == targetLocalId }
        if (targetPrinter == null) {
            printJob.fail("目标打印机已离线或未连接，请打开智印助手重新扫描")
            return
        }

        val docData = printJob.document.data
        if (docData == null) {
            printJob.fail("无法读取系统传入的打印文档流")
            return
        }

        serviceScope.launch(Dispatchers.IO) {
            val spoolFile = File(cacheDir, "sys_print_${System.currentTimeMillis()}.pdf")
            try {
                FileInputStream(docData.fileDescriptor).use { input ->
                    FileOutputStream(spoolFile).use { output -> input.copyTo(output) }
                }
                val pageCount = pipeline.documentProcessor.countPdfPages(spoolFile).coerceAtLeast(1)
                val loaded = LoadedDocument(
                    title = printJob.info.label?.ifBlank { "系统打印文档.pdf" } ?: "系统打印文档.pdf",
                    sourceType = "系统打印",
                    pdfFile = spoolFile,
                    pageCount = pageCount,
                    fileSizeBytes = spoolFile.length()
                )
                val settings = mapSystemAttributes(printJob.info.attributes, printJob.info.copies)
                val result = pipeline.executePrintJob(loaded, targetPrinter, settings)
                launch(Dispatchers.Main) {
                    if (result.isSuccess) {
                        printJob.complete()
                    } else {
                        printJob.fail(result.exceptionOrNull()?.message ?: "打印失败")
                    }
                }
            } catch (e: Exception) {
                launch(Dispatchers.Main) {
                    printJob.fail(e.message ?: "处理系统打印文档失败")
                }
            } finally {
                runCatching { spoolFile.delete() }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    private fun mapSystemAttributes(attrs: PrintAttributes, copies: Int): PrintSettings {
        val paper = when (attrs.mediaSize) {
            PrintAttributes.MediaSize.ISO_A5 -> PaperSize.A5
            PrintAttributes.MediaSize.ISO_B5 -> PaperSize.B5
            PrintAttributes.MediaSize.NA_LETTER -> PaperSize.LETTER
            PrintAttributes.MediaSize.NA_INDEX_4X6 -> PaperSize.PHOTO_4X6
            else -> PaperSize.A4
        }
        val colorMode = if (attrs.colorMode == PrintAttributes.COLOR_MODE_MONOCHROME) {
            ColorMode.MONOCHROME
        } else {
            ColorMode.COLOR
        }
        val duplex = when (attrs.duplexMode) {
            PrintAttributes.DUPLEX_MODE_LONG_EDGE -> DuplexMode.TWO_SIDED_LONG_EDGE
            PrintAttributes.DUPLEX_MODE_SHORT_EDGE -> DuplexMode.TWO_SIDED_SHORT_EDGE
            else -> DuplexMode.ONE_SIDED
        }
        val orientation = if (attrs.mediaSize?.isPortrait == false) {
            OrientationMode.LANDSCAPE
        } else {
            OrientationMode.AUTO
        }
        return PrintSettings(
            copies = copies.coerceIn(1, 99),
            paperSize = paper,
            colorMode = colorMode,
            duplexMode = duplex,
            orientation = orientation
        )
    }

    private inner class SmartPrinterDiscoverySession : PrinterDiscoverySession() {
        private var collectJob: Job? = null

        override fun onStartPrinterDiscovery(priorityList: MutableList<PrinterId>) {
            pipeline.startDiscovery()
            collectJob?.cancel()
            collectJob = serviceScope.launch {
                pipeline.allPrinters.collect { list ->
                    val androidPrinters = list.map { toAndroidPrinterInfo(it, includeCapabilities = false) }
                    addPrinters(androidPrinters)
                }
            }
        }

        override fun onStopPrinterDiscovery() {
            collectJob?.cancel()
        }

        override fun onValidatePrinters(printerIds: MutableList<PrinterId>) {
            val ids = printerIds.map { it.localId }.toSet()
            val matched = pipeline.allPrinters.value
                .filter { it.id in ids }
                .map { toAndroidPrinterInfo(it, includeCapabilities = true) }
            if (matched.isNotEmpty()) addPrinters(matched)
        }

        override fun onStartPrinterStateTracking(printerId: PrinterId) {
            val found = pipeline.allPrinters.value.firstOrNull { it.id == printerId.localId } ?: return
            addPrinters(listOf(toAndroidPrinterInfo(found, includeCapabilities = true)))
        }

        override fun onStopPrinterStateTracking(printerId: PrinterId) = Unit

        override fun onDestroy() {
            collectJob?.cancel()
        }

        private fun toAndroidPrinterInfo(
            printer: DiscoveredPrinter,
            includeCapabilities: Boolean
        ): PrinterInfo {
            val pid = generatePrinterId(printer.id)
            val status = if (printer.isOnline) PrinterInfo.STATUS_IDLE else PrinterInfo.STATUS_UNAVAILABLE
            val desc = "${printer.connectionType.label} · ${printer.driverMatch?.selectedDriver?.shortBadge ?: "自动驱动"}"

            val builder = PrinterInfo.Builder(pid, printer.name, status)
                .setDescription(desc)

            if (includeCapabilities) {
                val colorModes = if (printer.capabilities.supportsColor) {
                    PrintAttributes.COLOR_MODE_COLOR or PrintAttributes.COLOR_MODE_MONOCHROME
                } else {
                    PrintAttributes.COLOR_MODE_MONOCHROME
                }
                val allowDuplex = !printer.capabilities.duplexCapabilityKnown || printer.capabilities.supportsDuplex
                val duplexModes = if (allowDuplex) {
                    PrintAttributes.DUPLEX_MODE_NONE or
                        PrintAttributes.DUPLEX_MODE_LONG_EDGE or
                        PrintAttributes.DUPLEX_MODE_SHORT_EDGE
                } else {
                    PrintAttributes.DUPLEX_MODE_NONE
                }
                val capsBuilder = PrinterCapabilitiesInfo.Builder(pid)
                    .addMediaSize(PrintAttributes.MediaSize.ISO_A4, true)
                    .addMediaSize(PrintAttributes.MediaSize.ISO_A5, false)
                    .addMediaSize(PrintAttributes.MediaSize.ISO_B5, false)
                    .addMediaSize(PrintAttributes.MediaSize.NA_LETTER, false)
                    .addMediaSize(PrintAttributes.MediaSize.NA_INDEX_4X6, false)
                    .addResolution(PrintAttributes.Resolution("dpi300", "300 DPI 标准", 300, 300), true)
                    .addResolution(PrintAttributes.Resolution("dpi600", "600 DPI 高清", 600, 600), false)
                    .setColorModes(colorModes, if (printer.capabilities.supportsColor) PrintAttributes.COLOR_MODE_COLOR else PrintAttributes.COLOR_MODE_MONOCHROME)
                    .setDuplexModes(duplexModes, PrintAttributes.DUPLEX_MODE_NONE)
                    .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                builder.setCapabilities(capsBuilder.build())
            }
            return builder.build()
        }
    }
}
