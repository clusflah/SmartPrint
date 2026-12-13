package com.smartprint.app.model

import java.io.File
import java.util.UUID

enum class ScanOutputFormat(val label: String, val mimeType: String, val extension: String) {
    PDF("PDF", "application/pdf", "pdf"),
    JPEG("JPEG", "image/jpeg", "jpg")
}

enum class ScanColorMode(val labelZh: String, val labelEn: String, val esclValue: String) {
    COLOR("彩色", "Color", "RGB24"),
    GRAYSCALE("灰度", "Grayscale", "Grayscale8"),
    BLACK_WHITE("黑白文档", "B&W Doc", "BlackAndWhite1")
}

enum class ScanSource(val labelZh: String, val labelEn: String, val esclValue: String) {
    PLATEN("平板玻璃", "Flatbed", "Platen"),
    ADF("自动输稿器 (ADF)", "ADF Feeder", "Feeder")
}

enum class ScanResolution(val dpi: Int, val label: String) {
    DPI_150(150, "150 DPI"),
    DPI_200(200, "200 DPI"),
    DPI_300(300, "300 DPI"),
    DPI_600(600, "600 DPI")
}

enum class ScannerConnectionType(val labelZh: String, val labelEn: String) {
    WIFI_ESCL("Wi-Fi 扫描 (eSCL)", "Wi-Fi Scan (eSCL)"),
    WIFI_ESCLS("Wi-Fi 加密扫描 (eSCLS)", "Wi-Fi Scan (eSCLS)"),
    USB_ESCL("USB 扫描 (IPP-USB eSCL)", "USB Scan (eSCL)")
}

data class ScannerCapabilities(
    val makeAndModel: String? = null,
    val supportsPlaten: Boolean = true,
    val supportsAdf: Boolean = false,
    val supportedDpis: List<Int> = listOf(150, 300),
    val supportedColorModes: List<String> = listOf("RGB24", "Grayscale8"),
    val supportedFormats: List<String> = listOf("image/jpeg", "application/pdf"),
    val maxWidth300: Int = 2480,  // A4 width at 300 DPI
    val maxHeight300: Int = 3508  // A4 height at 300 DPI
)

data class DiscoveredScanner(
    val id: String,
    val name: String,
    val brand: PrinterBrand,
    val model: String,
    val connectionType: ScannerConnectionType,
    val baseUrl: String? = null, // e.g. http://192.168.1.50:80/eSCL
    val host: String? = null,
    val usbDeviceId: Int? = null,
    val hasUsbPermission: Boolean = false,
    val capabilities: ScannerCapabilities = ScannerCapabilities()
)

data class NormalizedPoint(
    val x: Float,
    val y: Float
) {
    fun clamped(): NormalizedPoint = NormalizedPoint(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
}

/**
 * Four document corners in normalized [0..1] coordinates relative to the EXIF-upright original photo:
 * topLeft -> topRight -> bottomRight -> bottomLeft (clockwise).
 */
data class DocumentQuad(
    val topLeft: NormalizedPoint,
    val topRight: NormalizedPoint,
    val bottomRight: NormalizedPoint,
    val bottomLeft: NormalizedPoint
) {
    fun asList(): List<NormalizedPoint> = listOf(topLeft, topRight, bottomRight, bottomLeft)

    fun isFullPage(epsilon: Float = 0.012f): Boolean {
        return topLeft.x <= epsilon && topLeft.y <= epsilon &&
            topRight.x >= 1f - epsilon && topRight.y <= epsilon &&
            bottomRight.x >= 1f - epsilon && bottomRight.y >= 1f - epsilon &&
            bottomLeft.x <= epsilon && bottomLeft.y >= 1f - epsilon
    }

    fun isConvex(): Boolean {
        val pts = asList()
        var sign = 0
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            val c = pts[(i + 2) % 4]
            val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            if (kotlin.math.abs(cross) < 1e-6f) return false
            val s = if (cross > 0f) 1 else -1
            if (sign == 0) sign = s else if (sign != s) return false
        }
        return true
    }

    fun area(): Float {
        val pts = asList()
        var sum = 0f
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            sum += a.x * b.y - b.x * a.y
        }
        return kotlin.math.abs(sum) * 0.5f
    }

    companion object {
        val FULL_PAGE = DocumentQuad(
            topLeft = NormalizedPoint(0f, 0f),
            topRight = NormalizedPoint(1f, 0f),
            bottomRight = NormalizedPoint(1f, 1f),
            bottomLeft = NormalizedPoint(0f, 1f)
        )

        fun defaultInset(margin: Float = 0.08f): DocumentQuad = DocumentQuad(
            topLeft = NormalizedPoint(margin, margin),
            topRight = NormalizedPoint(1f - margin, margin),
            bottomRight = NormalizedPoint(1f - margin, 1f - margin),
            bottomLeft = NormalizedPoint(margin, 1f - margin)
        )
    }
}

data class ScanSettings(
    val outputFormat: ScanOutputFormat = ScanOutputFormat.PDF,
    val colorMode: ScanColorMode = ScanColorMode.COLOR,
    val resolution: ScanResolution = ScanResolution.DPI_300,
    val source: ScanSource = ScanSource.PLATEN,
    val autoCropAndDeskew: Boolean = true,
    val enhanceDocument: Boolean = false
)

data class ScannedPage(
    val id: String = UUID.randomUUID().toString(),
    val originalFile: File,
    val displayFile: File = originalFile,
    val rotationDeg: Int = 0,
    val enhanced: Boolean = false,
    val cropQuad: DocumentQuad? = null,
    val autoDetectedQuad: DocumentQuad? = null
)
