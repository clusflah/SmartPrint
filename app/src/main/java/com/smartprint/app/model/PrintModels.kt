package com.smartprint.app.model

import java.util.UUID

enum class ConnectionType(val label: String) {
    WIFI_IPP("Wi-Fi (IPP)"),
    WIFI_IPPS("Wi-Fi (IPPS 加密)"),
    WIFI_RAW_9100("Wi-Fi (RAW 9100)"),
    USB_IPP("USB (IPP-over-USB)"),
    USB_RAW("USB (直连协议)")
}

enum class PrinterBrand(val displayName: String, val usbVendorIds: Set<Int> = emptySet()) {
    HP("惠普 HP", setOf(0x03F0)),
    CANON("佳能 Canon", setOf(0x04A9)),
    EPSON("爱普生 Epson", setOf(0x04B8)),
    BROTHER("兄弟 Brother", setOf(0x04F9)),
    PANTUM("奔图 Pantum", setOf(0x232B)),
    LENOVO("联想 Lenovo", setOf(0x17EF)),
    SAMSUNG("三星 Samsung", setOf(0x04E8)),
    XEROX("施乐 Xerox", setOf(0x0924)),
    RICOH("理光 Ricoh", setOf(0x05CA)),
    KYOCERA("京瓷 Kyocera", setOf(0x0482)),
    LEXMARK("利盟 Lexmark", setOf(0x043D)),
    DELI("得力 Deli", setOf(0x2D84)),
    GENERIC("通用打印机");

    companion object {
        fun detect(text: String?, usbVendorId: Int? = null): PrinterBrand {
            if (usbVendorId != null) {
                entries.firstOrNull { usbVendorId in it.usbVendorIds }?.let { return it }
            }
            val lower = text.orEmpty().lowercase()
            return when {
                "hewlett" in lower || "hp " in lower || lower.startsWith("hp") || "laserjet" in lower || "deskjet" in lower || "officejet" in lower || "envy" in lower || "smart tank" in lower -> HP
                "canon" in lower || "pixma" in lower || "maxify" in lower || "imageclass" in lower || "mf" in lower && "canon" in lower -> CANON
                "epson" in lower || "ecotank" in lower || "workforce" in lower || "expression" in lower || "stylus" in lower -> EPSON
                "brother" in lower || "dcp-" in lower || "mfc-" in lower || "hl-" in lower -> BROTHER
                "pantum" in lower -> PANTUM
                "lenovo" in lower -> LENOVO
                "samsung" in lower -> SAMSUNG
                "xerox" in lower || "fuji" in lower -> XEROX
                "ricoh" in lower -> RICOH
                "kyocera" in lower -> KYOCERA
                "lexmark" in lower -> LEXMARK
                "deli" in lower -> DELI
                else -> GENERIC
            }
        }
    }
}

enum class DriverLanguage(
    val displayName: String,
    val mimeType: String,
    val shortBadge: String,
    val description: String
) {
    PDF(
        displayName = "原生 PDF 矢量驱动",
        mimeType = "application/pdf",
        shortBadge = "PDF",
        description = "最高清晰度，直接发送矢量文档，文字锐利无损"
    ),
    PCLM(
        displayName = "Mopria PCLm 通用驱动",
        mimeType = "application/PCLm",
        shortBadge = "PCLm",
        description = "Mopria 认证打印机通用标准，兼容惠普/佳能/爱普生/奔图等主流机型"
    ),
    PWG_RASTER(
        displayName = "IPP Everywhere (PWG 光栅)",
        mimeType = "image/pwg-raster",
        shortBadge = "PWG",
        description = "国际无驱打印标准，广泛适配现代 Wi-Fi 与 USB 打印机"
    ),
    URF(
        displayName = "AirPrint (URF 光栅)",
        mimeType = "image/urf",
        shortBadge = "URF",
        description = "Apple AirPrint 标准光栅格式，广泛兼容近十年家用喷墨与激光机"
    ),
    PCL5E_RASTER(
        displayName = "PCL 5e/3 通用激光/喷墨驱动",
        mimeType = "application/vnd.hp-PCL",
        shortBadge = "PCL",
        description = "经典惠普/兄弟/联想/施乐等传统 USB 与 9100 端口打印机通用驱动"
    ),
    JPEG(
        displayName = "JPEG 图像直出",
        mimeType = "image/jpeg",
        shortBadge = "JPEG",
        description = "基础图像兼容模式，适用于仅开放图像通道的机型"
    ),
    UNSUPPORTED_GDI(
        displayName = "私有 GDI 协议（尝试 PCL 兼容）",
        mimeType = "application/octet-stream",
        shortBadge = "GDI",
        description = "该旧款机型未声明标准打印语言，将尝试通用 PCL 兼容模式或建议通过共享打印"
    )
}

enum class PaperSize(
    val displayName: String,
    val widthMm: Float,
    val heightMm: Float,
    val pwgName: String
) {
    A4("A4 (210×297mm)", 210f, 297f, "iso_a4_210x297mm"),
    A5("A5 (148×210mm)", 148f, 210f, "iso_a5_148x210mm"),
    B5("B5 (176×250mm)", 176f, 250f, "iso_b5_176x250mm"),
    LETTER("Letter (216×279mm)", 215.9f, 279.4f, "na_letter_8.5x11in"),
    PHOTO_4X6("照片 6寸 (102×152mm)", 101.6f, 152.4f, "na_index-4x6_4x6in");

    val widthPoints: Int get() = (widthMm / 25.4f * 72f).toInt()
    val heightPoints: Int get() = (heightMm / 25.4f * 72f).toInt()

    fun pixelWidth(dpi: Int): Int = (widthMm / 25.4f * dpi).toInt()
    fun pixelHeight(dpi: Int): Int = (heightMm / 25.4f * dpi).toInt()
}

enum class ColorMode(val displayName: String, val ippValue: String) {
    COLOR("彩色打印", "color"),
    MONOCHROME("黑白灰度", "monochrome"),
    DOCUMENT_ENHANCED_BW("文档清晰黑白（去底灰）", "monochrome")
}

enum class DuplexMode(val displayName: String, val ippValue: String) {
    ONE_SIDED("单面打印", "one-sided"),
    TWO_SIDED_LONG_EDGE("双面（长边翻转）", "two-sided-long-edge"),
    TWO_SIDED_SHORT_EDGE("双面（短边翻转）", "two-sided-short-edge")
}

enum class OrientationMode(val displayName: String, val ippEnum: Int) {
    AUTO("自动适配", 3),
    PORTRAIT("纵向", 3),
    LANDSCAPE("横向", 4)
}

enum class PagesPerSheet(val count: Int, val displayName: String) {
    ONE(1, "每页 1 版"),
    TWO(2, "每页 2 合 1"),
    FOUR(4, "每页 4 合 1")
}

enum class PrintQuality(val displayName: String, val ippEnum: Int, val preferredDpi: Int) {
    DRAFT("草稿省墨 (150 DPI)", 3, 150),
    NORMAL("标准文档 (300 DPI)", 4, 300),
    HIGH("高清文档 (600 DPI)", 5, 600)
}

data class InkMarker(
    val name: String,
    val colorHex: String?,
    val level: Int // 0..100, or < 0 if unknown
)

data class PrinterCapabilities(
    val supportedFormats: List<String> = emptyList(),
    val supportedMedia: List<String> = emptyList(),
    val supportsColor: Boolean = true,
    val supportsDuplex: Boolean = false,
    val duplexCapabilityKnown: Boolean = false,
    val supportedDpis: List<Int> = listOf(300),
    val defaultDpi: Int = 300,
    val markers: List<InkMarker> = emptyList(),
    val printerState: Int = 3, // 3=idle, 4=processing, 5=stopped
    val stateReasons: List<String> = emptyList(),
    val ieee1284DeviceId: String? = null,
    val rawCommandSets: List<String> = emptyList(),
    val location: String? = null,
    val info: String? = null,
    val firmwareOrMakeModel: String? = null
) {
    val stateLabel: String
        get() = when (printerState) {
            3 -> "就绪"
            4 -> "打印中"
            5 -> "暂停/异常"
            else -> "已连接"
        }
}

data class DriverMatchResult(
    val selectedDriver: DriverLanguage,
    val confidence: Int, // 0..100
    val reason: String,
    val availableDrivers: List<DriverLanguage>,
    val warning: String? = null
)

data class DiscoveredPrinter(
    val id: String,
    val name: String,
    val brand: PrinterBrand,
    val model: String,
    val connectionType: ConnectionType,
    val host: String? = null,
    val port: Int = 631,
    val resourcePath: String = "/ipp/print",
    val usbDeviceId: Int? = null,
    val usbDeviceName: String? = null,
    val usbVendorId: Int? = null,
    val usbProductId: Int? = null,
    val hasUsbPermission: Boolean = false,
    val capabilities: PrinterCapabilities = PrinterCapabilities(),
    val driverMatch: DriverMatchResult? = null,
    val isOnline: Boolean = true,
    val isManuallyAdded: Boolean = false,
    val lastSeenMs: Long = System.currentTimeMillis()
) {
    val ippUri: String
        get() {
            val cleanPath = if (resourcePath.startsWith("/")) resourcePath else "/$resourcePath"
            return when (connectionType) {
                ConnectionType.WIFI_IPPS -> "ipps://$host:$port$cleanPath"
                ConnectionType.USB_IPP -> "ipp://localhost/ipp/print"
                else -> "ipp://$host:$port$cleanPath"
            }
        }

    val httpEndpointUrl: String
        get() {
            val cleanPath = if (resourcePath.startsWith("/")) resourcePath else "/$resourcePath"
            val scheme = if (connectionType == ConnectionType.WIFI_IPPS) "https" else "http"
            return "$scheme://$host:$port$cleanPath"
        }

    val connectionSummary: String
        get() = when (connectionType) {
            ConnectionType.WIFI_IPP, ConnectionType.WIFI_IPPS -> "${connectionType.label} · $host:$port"
            ConnectionType.WIFI_RAW_9100 -> "Wi-Fi RAW · $host:$port"
            ConnectionType.USB_IPP -> "USB OTG · IPP-over-USB"
            ConnectionType.USB_RAW -> "USB OTG · 设备 #$usbDeviceId"
        }
}

data class PrintSettings(
    val copies: Int = 1,
    val pageRangeText: String = "", // empty means all pages, e.g. "1-3, 5"
    val paperSize: PaperSize = PaperSize.A4,
    val colorMode: ColorMode = ColorMode.COLOR,
    val duplexMode: DuplexMode = DuplexMode.ONE_SIDED,
    val orientation: OrientationMode = OrientationMode.AUTO,
    val pagesPerSheet: PagesPerSheet = PagesPerSheet.ONE,
    val quality: PrintQuality = PrintQuality.NORMAL,
    val fitToPage: Boolean = true,
    val marginMm: Float = 6f,
    val driverOverride: DriverLanguage? = null
)

enum class PrintJobStatus(val label: String) {
    PREPARING("正在渲染文档"),
    SENDING("正在发送到打印机"),
    PRINTING("打印机处理中"),
    COMPLETED("打印完成"),
    FAILED("打印失败"),
    CANCELED("已取消")
}

data class PrintJobRecord(
    val id: String = UUID.randomUUID().toString(),
    val documentName: String,
    val printerId: String,
    val printerName: String,
    val driverUsed: DriverLanguage,
    val pageCount: Int,
    val copies: Int,
    val status: PrintJobStatus,
    val progress: Float = 0f,
    val detailMessage: String = "",
    val remoteJobId: Int? = null,
    val timestampMs: Long = System.currentTimeMillis()
)
