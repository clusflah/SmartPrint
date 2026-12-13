package com.smartprint.app.driver

import com.smartprint.app.model.ConnectionType
import com.smartprint.app.model.DiscoveredPrinter
import com.smartprint.app.model.DriverLanguage
import com.smartprint.app.model.DriverMatchResult
import com.smartprint.app.model.PrinterBrand
import com.smartprint.app.model.PrinterCapabilities
import com.smartprint.app.protocol.Ieee1284Parser

/**
 * Automatic Printer Driver Matching Engine.
 * Inspects IPP `document-format-supported`, mDNS TXT `pdl`, USB IEEE 1284 `CMD`,
 * and transport type to automatically select the highest-fidelity compatible driver.
 */
object DriverSelectionEngine {

    fun match(
        connectionType: ConnectionType,
        brand: PrinterBrand,
        capabilities: PrinterCapabilities
    ): DriverMatchResult {
        val formatsLower = capabilities.supportedFormats.map { it.lowercase() }
        val cmdsUpper = capabilities.rawCommandSets.map { it.uppercase() }.ifEmpty {
            Ieee1284Parser.parse(capabilities.ieee1284DeviceId)?.commandSets?.map { it.uppercase() }.orEmpty()
        }

        val supportsPdf = formatsLower.any { it == "application/pdf" || it.contains("pdf") } ||
            cmdsUpper.any { it == "PDF" || it.contains("PDF") }
        val supportsPclm = formatsLower.any { it == "application/pclm" || it.contains("pclm") } ||
            cmdsUpper.any { it.contains("PCLM") }
        val supportsPwg = formatsLower.any { it == "image/pwg-raster" || it.contains("pwg-raster") } ||
            cmdsUpper.any { it.contains("PWG") }
        val supportsUrf = formatsLower.any { it == "image/urf" || it.contains("urf") } ||
            cmdsUpper.any { it == "URF" || it.contains("APPLE") }
        val supportsPcl = formatsLower.any { it.contains("hp-pcl") || it.contains("pcl") } ||
            cmdsUpper.any { it == "PCL" || it.startsWith("PCL") || it.contains("PJL") || it == "HBP" }
        val supportsJpeg = formatsLower.any { it == "image/jpeg" }

        val available = mutableListOf<DriverLanguage>()

        return when (connectionType) {
            ConnectionType.WIFI_IPP, ConnectionType.WIFI_IPPS, ConnectionType.USB_IPP -> {
                if (supportsPdf) available.add(DriverLanguage.PDF)
                if (supportsPclm) available.add(DriverLanguage.PCLM)
                if (supportsPwg) available.add(DriverLanguage.PWG_RASTER)
                if (supportsUrf) available.add(DriverLanguage.URF)
                if (supportsPcl) available.add(DriverLanguage.PCL5E_RASTER)
                if (supportsJpeg) available.add(DriverLanguage.JPEG)

                // Always allow PWG / PCLm / PDF fallback options for manual override
                if (DriverLanguage.PDF !in available) available.add(DriverLanguage.PDF)
                if (DriverLanguage.PWG_RASTER !in available) available.add(DriverLanguage.PWG_RASTER)
                if (DriverLanguage.PCLM !in available) available.add(DriverLanguage.PCLM)
                if (DriverLanguage.URF !in available) available.add(DriverLanguage.URF)

                val via = if (connectionType == ConnectionType.USB_IPP) "IPP-over-USB" else "Wi-Fi IPP"
                when {
                    supportsPdf -> DriverMatchResult(
                        selectedDriver = DriverLanguage.PDF,
                        confidence = 99,
                        reason = "通过 $via 探测到原生 PDF 支持，自动启用矢量无损打印",
                        availableDrivers = available.distinct()
                    )
                    supportsPclm -> DriverMatchResult(
                        selectedDriver = DriverLanguage.PCLM,
                        confidence = 96,
                        reason = "通过 $via 探测到 Mopria PCLm 支持，自动启用通用文档光栅驱动",
                        availableDrivers = available.distinct()
                    )
                    supportsPwg -> DriverMatchResult(
                        selectedDriver = DriverLanguage.PWG_RASTER,
                        confidence = 95,
                        reason = "通过 $via 探测到 IPP Everywhere (PWG Raster) 标准，免驱直连",
                        availableDrivers = available.distinct()
                    )
                    supportsUrf -> DriverMatchResult(
                        selectedDriver = DriverLanguage.URF,
                        confidence = 93,
                        reason = "通过 $via 探测到 AirPrint (URF) 支持，自动启用 URF 光栅驱动",
                        availableDrivers = available.distinct()
                    )
                    supportsJpeg -> DriverMatchResult(
                        selectedDriver = DriverLanguage.JPEG,
                        confidence = 82,
                        reason = "打印机仅声明 JPEG 通道，自动使用图像直出驱动",
                        availableDrivers = available.distinct()
                    )
                    else -> DriverMatchResult(
                        selectedDriver = DriverLanguage.PWG_RASTER,
                        confidence = 75,
                        reason = "未完整返回格式列表，默认采用 IPP Everywhere (PWG Raster) 通用标准",
                        availableDrivers = available.distinct(),
                        warning = "如打印异常，可在打印设置中手动切换为 PDF / PCLm / URF"
                    )
                }
            }

            ConnectionType.WIFI_RAW_9100, ConnectionType.USB_RAW -> {
                val via = if (connectionType == ConnectionType.USB_RAW) "USB IEEE-1284" else "TCP 9100"
                if (supportsPdf) available.add(DriverLanguage.PDF)
                if (supportsPcl) available.add(DriverLanguage.PCL5E_RASTER)
                if (supportsPclm) available.add(DriverLanguage.PCLM)
                if (supportsPwg) available.add(DriverLanguage.PWG_RASTER)
                if (DriverLanguage.PCL5E_RASTER !in available) available.add(DriverLanguage.PCL5E_RASTER)
                if (DriverLanguage.PDF !in available) available.add(DriverLanguage.PDF)

                val knownGdiOnly = cmdsUpper.isNotEmpty() &&
                    !supportsPdf && !supportsPcl && !supportsPclm && !supportsPwg &&
                    cmdsUpper.any {
                        it.contains("CAPT") || it.contains("CARPS") || it.contains("UFR") ||
                            it.contains("ZJS") || it.contains("GDI") || it.contains("SPL") ||
                            it.contains("ESCPR") || it.contains("BJL")
                    }

                when {
                    supportsPdf -> DriverMatchResult(
                        selectedDriver = DriverLanguage.PDF,
                        confidence = 95,
                        reason = "通过 $via 识别到 PDF 直打指令集，自动启用 PDF 驱动",
                        availableDrivers = available.distinct()
                    )
                    supportsPcl -> DriverMatchResult(
                        selectedDriver = DriverLanguage.PCL5E_RASTER,
                        confidence = 92,
                        reason = "通过 $via 识别到 PCL/PJL 指令集，自动适配 PCL 5e/3 通用驱动",
                        availableDrivers = available.distinct()
                    )
                    knownGdiOnly -> DriverMatchResult(
                        selectedDriver = DriverLanguage.UNSUPPORTED_GDI,
                        confidence = 40,
                        reason = "检测到私有主机协议 (${cmdsUpper.joinToString(",")})，将回退尝试通用 PCL 模式",
                        availableDrivers = available.distinct(),
                        warning = "${brand.displayName} 该型号为老款私有 GDI 协议，若 USB 直连不出纸，建议使用 Wi-Fi/IPP 或局域网共享打印。"
                    )
                    else -> DriverMatchResult(
                        selectedDriver = DriverLanguage.PCL5E_RASTER,
                        confidence = 78,
                        reason = "未获取到完整指令集，按 ${brand.displayName} 传统机型默认适配 PCL 通用驱动",
                        availableDrivers = available.distinct(),
                        warning = "如打印机支持直接解析 PDF，可在打印设置中手动切换为原生 PDF 驱动"
                    )
                }
            }
        }
    }

    fun enrich(printer: DiscoveredPrinter): DiscoveredPrinter {
        val result = match(printer.connectionType, printer.brand, printer.capabilities)
        return printer.copy(driverMatch = result)
    }
}
