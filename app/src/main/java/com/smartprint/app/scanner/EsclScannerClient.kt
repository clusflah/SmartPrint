package com.smartprint.app.scanner

import android.annotation.SuppressLint
import android.hardware.usb.UsbDevice
import com.smartprint.app.model.DiscoveredScanner
import com.smartprint.app.model.ScanResolution
import com.smartprint.app.model.ScanSettings
import com.smartprint.app.model.ScanSource
import com.smartprint.app.model.ScannerCapabilities
import com.smartprint.app.model.ScannerConnectionType
import com.smartprint.app.transport.UsbDeviceTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Standard eSCL / AirScan (Mopria Scan) client supporting:
 * - Wi-Fi HTTP & HTTPS (self-signed LAN cert tolerant)
 * - USB IPP-over-USB eSCL (HP, Canon, Epson, Brother modern multifunction printers)
 */
class EsclScannerClient(
    private val usbTransport: UsbDeviceTransport
) {
    private val xmlMediaType = "text/xml; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient by lazy { createLanFriendlyClient() }

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun createLanFriendlyClient(): OkHttpClient {
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        }
        return OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    suspend fun queryWifiCapabilities(baseUrl: String): Result<ScannerCapabilities> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "${baseUrl.trimEnd('/')}/ScannerCapabilities"
                val req = Request.Builder().url(url).get().build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val bytes = resp.body?.bytes() ?: throw IOException("Empty eSCL capabilities")
                    parseCapabilitiesXml(bytes)
                }
            }
        }

    suspend fun queryUsbCapabilities(device: UsbDevice): Result<ScannerCapabilities> =
        withContext(Dispatchers.IO) {
            runCatching {
                val resp = usbTransport.executeHttpOverUsb(
                    device = device,
                    method = "GET",
                    path = "/eSCL/ScannerCapabilities",
                    timeoutMs = 8_000L
                )
                if (!resp.isSuccessful || resp.body.isEmpty()) {
                    throw IOException("USB eSCL HTTP ${resp.statusCode}")
                }
                parseCapabilitiesXml(resp.body)
            }
        }

    /**
     * Executes an eSCL scan job (Flatbed Platen or ADF multi-page) and saves scanned image/PDF pages to outputDir.
     */
    suspend fun scanPages(
        scanner: DiscoveredScanner,
        usbDevice: UsbDevice?,
        settings: ScanSettings,
        outputDir: File,
        onProgress: (String) -> Unit
    ): Result<List<File>> = withContext(Dispatchers.IO) {
        runCatching {
            outputDir.mkdirs()
            val caps = scanner.capabilities
            val effectiveDpi = pickSupportedDpi(settings.resolution, caps.supportedDpis)
            val effectiveColor = pickSupportedColor(settings.colorMode.esclValue, caps.supportedColorModes)
            val effectiveSource = if (settings.source == ScanSource.ADF && caps.supportsAdf) {
                ScanSource.ADF
            } else {
                ScanSource.PLATEN
            }

            // Always request JPEG from eSCL when supported so we can preview, rotate, enhance, and merge multi-page PDF cleanly
            val requestFormat = if (caps.supportedFormats.any { it.equals("image/jpeg", ignoreCase = true) }) {
                "image/jpeg"
            } else {
                caps.supportedFormats.firstOrNull() ?: "image/jpeg"
            }

            val xmlPayload = buildScanSettingsXml(
                width300 = caps.maxWidth300.coerceIn(1200, 2550),
                height300 = caps.maxHeight300.coerceIn(1500, 3550),
                dpi = effectiveDpi,
                colorMode = effectiveColor,
                inputSource = effectiveSource.esclValue,
                documentFormat = requestFormat
            )

            onProgress("正在启动扫描任务...")

            if (scanner.connectionType == ScannerConnectionType.USB_ESCL) {
                val dev = usbDevice ?: throw IOException("USB 扫描仪已断开")
                scanViaUsb(dev, xmlPayload, effectiveSource, outputDir, onProgress)
            } else {
                val base = scanner.baseUrl ?: throw IOException("扫描仪地址无效")
                scanViaWifi(base, xmlPayload, effectiveSource, outputDir, onProgress)
            }
        }
    }

    private fun scanViaWifi(
        baseUrl: String,
        xmlPayload: String,
        source: ScanSource,
        outputDir: File,
        onProgress: (String) -> Unit
    ): List<File> {
        val cleanBase = baseUrl.trimEnd('/')
        val createReq = Request.Builder()
            .url("$cleanBase/ScanJobs")
            .post(xmlPayload.toRequestBody(xmlMediaType))
            .build()

        val jobLocation = httpClient.newCall(createReq).execute().use { resp ->
            if (resp.code != 201 && !resp.isSuccessful) {
                throw IOException("扫描仪拒绝请求 (HTTP ${resp.code})")
            }
            resp.header("Location") ?: throw IOException("扫描仪未返回任务地址 (Location)")
        }

        val jobUrl = resolveJobUrl(cleanBase, jobLocation)
        val savedFiles = mutableListOf<File>()
        val maxPages = if (source == ScanSource.ADF) 50 else 1

        try {
            for (pageIndex in 1..maxPages) {
                onProgress(if (source == ScanSource.ADF) "正在扫描第 $pageIndex 页..." else "正在扫描文稿，请稍候...")
                val docReq = Request.Builder().url("$jobUrl/NextDocument").get().build()
                httpClient.newCall(docReq).execute().use { resp ->
                    if (resp.code == 404) {
                        return savedFiles
                    }
                    if (resp.code == 503) {
                        // Scanner warming up / busy: brief retry once
                        Thread.sleep(1500)
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        if (savedFiles.isNotEmpty()) return savedFiles
                        throw IOException("读取扫描图像失败 (HTTP ${resp.code})")
                    }
                    val bytes = resp.body?.bytes() ?: ByteArray(0)
                    if (bytes.isEmpty()) return savedFiles
                    val ext = if (resp.header("Content-Type")?.contains("pdf", ignoreCase = true) == true) "pdf" else "jpg"
                    val outFile = File(outputDir, "scan_${System.currentTimeMillis()}_p$pageIndex.$ext")
                    FileOutputStream(outFile).use { it.write(bytes) }
                    savedFiles.add(outFile)
                }
            }
        } finally {
            // Best-effort cleanup of completed eSCL job
            runCatching {
                httpClient.newCall(Request.Builder().url(jobUrl).delete().build()).execute().close()
            }
        }

        if (savedFiles.isEmpty()) {
            throw IOException("未获取到扫描图像，请检查文稿是否已放好")
        }
        return savedFiles
    }

    private suspend fun scanViaUsb(
        device: UsbDevice,
        xmlPayload: String,
        source: ScanSource,
        outputDir: File,
        onProgress: (String) -> Unit
    ): List<File> {
        val createResp = usbTransport.executeHttpOverUsb(
            device = device,
            method = "POST",
            path = "/eSCL/ScanJobs",
            contentType = "text/xml; charset=utf-8",
            body = xmlPayload.toByteArray(Charsets.UTF_8),
            timeoutMs = 20_000L
        )
        if (createResp.statusCode != 201 && !createResp.isSuccessful) {
            throw IOException("USB 扫描仪拒绝请求 (HTTP ${createResp.statusCode})")
        }
        val location = createResp.header("Location")
            ?: throw IOException("USB 扫描仪未返回任务路径")
        val jobPath = location.substringAfter("localhost", location).let {
            if (it.startsWith("http")) "/" + it.substringAfter("://").substringAfter('/') else it
        }.trimEnd('/')

        val savedFiles = mutableListOf<File>()
        val maxPages = if (source == ScanSource.ADF) 50 else 1

        try {
            for (pageIndex in 1..maxPages) {
                onProgress(if (source == ScanSource.ADF) "正在通过 USB 扫描第 $pageIndex 页..." else "正在通过 USB 扫描文稿...")
                val docResp = usbTransport.executeHttpOverUsb(
                    device = device,
                    method = "GET",
                    path = "$jobPath/NextDocument",
                    timeoutMs = 90_000L
                )
                if (docResp.statusCode == 404) break
                if (!docResp.isSuccessful || docResp.body.isEmpty()) {
                    if (savedFiles.isNotEmpty()) break
                    throw IOException("读取 USB 扫描数据失败 (HTTP ${docResp.statusCode})")
                }
                val ext = if (docResp.header("Content-Type")?.contains("pdf", ignoreCase = true) == true) "pdf" else "jpg"
                val outFile = File(outputDir, "scan_usb_${System.currentTimeMillis()}_p$pageIndex.$ext")
                FileOutputStream(outFile).use { it.write(docResp.body) }
                savedFiles.add(outFile)
            }
        } finally {
            runCatching {
                usbTransport.executeHttpOverUsb(device, "DELETE", jobPath, timeoutMs = 4_000L)
            }
        }

        if (savedFiles.isEmpty()) {
            throw IOException("未从 USB 扫描仪获取到图像数据")
        }
        return savedFiles
    }

    private fun resolveJobUrl(baseUrl: String, location: String): String {
        val trimmed = location.trim().trimEnd('/')
        return when {
            trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("/") -> {
                val origin = baseUrl.substringBefore("/eSCL", baseUrl).trimEnd('/')
                "$origin$trimmed"
            }
            else -> "$baseUrl/$trimmed"
        }
    }

    private fun pickSupportedDpi(desired: ScanResolution, supported: List<Int>): Int {
        if (supported.isEmpty()) return desired.dpi
        return supported.minByOrNull { kotlin.math.abs(it - desired.dpi) } ?: desired.dpi
    }

    private fun pickSupportedColor(desired: String, supported: List<String>): String {
        if (supported.isEmpty()) return desired
        return supported.firstOrNull { it.equals(desired, ignoreCase = true) }
            ?: supported.firstOrNull { it.contains("RGB", ignoreCase = true) }
            ?: supported.first()
    }

    companion object {
        fun buildScanSettingsXml(
            width300: Int,
            height300: Int,
            dpi: Int,
            colorMode: String,
            inputSource: String,
            documentFormat: String
        ): String = """
            <?xml version="1.0" encoding="UTF-8"?>
            <scan:ScanSettings xmlns:pwg="http://www.pwg.org/schemas/2010/12/sm" xmlns:scan="http://schemas.hp.com/imaging/escl/2011/05/03">
              <pwg:Version>2.0</pwg:Version>
              <scan:Intent>Document</scan:Intent>
              <pwg:ScanRegions>
                <pwg:ScanRegion>
                  <pwg:Height>$height300</pwg:Height>
                  <pwg:ContentRegionUnits>escl:ThreeHundredthsOfInches</pwg:ContentRegionUnits>
                  <pwg:Width>$width300</pwg:Width>
                  <pwg:XOffset>0</pwg:XOffset>
                  <pwg:YOffset>0</pwg:YOffset>
                </pwg:ScanRegion>
              </pwg:ScanRegions>
              <scan:InputSource>$inputSource</scan:InputSource>
              <scan:ColorMode>$colorMode</scan:ColorMode>
              <scan:XResolution>$dpi</scan:XResolution>
              <scan:YResolution>$dpi</scan:YResolution>
              <pwg:DocumentFormat>$documentFormat</pwg:DocumentFormat>
            </scan:ScanSettings>
        """.trimIndent()

        fun parseCapabilitiesXml(xmlBytes: ByteArray): ScannerCapabilities {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            }
            val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
            val allNodes = doc.getElementsByTagName("*")

            var makeAndModel: String? = null
            var supportsPlaten = false
            var supportsAdf = false
            val dpis = linkedSetOf<Int>()
            val colorModes = linkedSetOf<String>()
            val formats = linkedSetOf<String>()
            var maxW = 2480
            var maxH = 3508

            for (i in 0 until allNodes.length) {
                val el = allNodes.item(i) as? Element ?: continue
                val name = el.localName ?: el.nodeName.substringAfter(':')
                val text = el.textContent?.trim().orEmpty()
                when (name) {
                    "MakeAndModel" -> if (text.isNotEmpty() && makeAndModel == null) makeAndModel = text
                    "Platen" -> supportsPlaten = true
                    "Adf" -> supportsAdf = true
                    "XResolution" -> text.toIntOrNull()?.takeIf { it in 75..1200 }?.let { dpis.add(it) }
                    "ColorMode" -> if (text.isNotEmpty()) colorModes.add(text)
                    "DocumentFormat", "DocumentFormatExt" -> if (text.isNotEmpty()) formats.add(text)
                    "MaxWidth" -> text.toIntOrNull()?.takeIf { it in 1000..4000 }?.let { maxW = it }
                    "MaxHeight" -> text.toIntOrNull()?.takeIf { it in 1000..5000 }?.let { maxH = it }
                }
            }

            return ScannerCapabilities(
                makeAndModel = makeAndModel,
                supportsPlaten = supportsPlaten || !supportsAdf,
                supportsAdf = supportsAdf,
                supportedDpis = dpis.sorted().ifEmpty { listOf(150, 300) },
                supportedColorModes = colorModes.toList().ifEmpty { listOf("RGB24", "Grayscale8") },
                supportedFormats = formats.toList().ifEmpty { listOf("image/jpeg", "application/pdf") },
                maxWidth300 = maxW,
                maxHeight300 = maxH
            )
        }
    }
}
