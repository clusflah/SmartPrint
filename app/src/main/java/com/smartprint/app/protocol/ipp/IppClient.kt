package com.smartprint.app.protocol.ipp

import android.annotation.SuppressLint
import com.smartprint.app.model.InkMarker
import com.smartprint.app.model.PrinterCapabilities
import com.smartprint.app.protocol.Ieee1284Parser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * HTTP/HTTPS IPP Client with LAN self-signed TLS tolerance (required for most HP/Canon/Epson/Brother IPPS printers).
 */
class IppClient {

    private val requestIdCounter = AtomicInteger(100)
    private val ippMediaType = "application/ipp".toMediaType()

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
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    suspend fun queryCapabilities(
        httpUrl: String,
        ippUri: String
    ): Result<Pair<PrinterCapabilities, IppCodec.IppPacket>> = withContext(Dispatchers.IO) {
        runCatching {
            // Try IPP 2.0 first, fallback to IPP 1.1 if printer rejects 2.0
            var responsePacket = executeIppRaw(
                httpUrl = httpUrl,
                ippHeader = IppCodec.buildGetPrinterAttributesRequest(
                    printerUri = ippUri,
                    requestId = requestIdCounter.incrementAndGet(),
                    majorVersion = 2,
                    minorVersion = 0
                ),
                payloadFile = null,
                onProgress = null
            )

            if (responsePacket.operationOrStatus == 0x0503) {
                responsePacket = executeIppRaw(
                    httpUrl = httpUrl,
                    ippHeader = IppCodec.buildGetPrinterAttributesRequest(
                        printerUri = ippUri,
                        requestId = requestIdCounter.incrementAndGet(),
                        majorVersion = 1,
                        minorVersion = 1
                    ),
                    payloadFile = null,
                    onProgress = null
                )
            }

            parseCapabilities(responsePacket) to responsePacket
        }
    }

    suspend fun printFile(
        httpUrl: String,
        ippUri: String,
        jobName: String,
        documentFormat: String,
        copies: Int,
        media: String,
        colorMode: String,
        sides: String,
        printQuality: Int,
        orientationEnum: Int?,
        payloadFile: File,
        onProgress: (Float) -> Unit
    ): Result<IppCodec.IppPacket> = withContext(Dispatchers.IO) {
        runCatching {
            val header = IppCodec.buildPrintJobHeader(
                printerUri = ippUri,
                jobName = jobName,
                documentFormat = documentFormat,
                copies = copies,
                media = media,
                colorMode = colorMode,
                sides = sides,
                printQuality = printQuality,
                orientationEnum = orientationEnum,
                requestId = requestIdCounter.incrementAndGet(),
                majorVersion = 2,
                minorVersion = 0
            )
            var response = executeIppRaw(httpUrl, header, payloadFile, onProgress)
            if (response.operationOrStatus == 0x0503) {
                val fallbackHeader = IppCodec.buildPrintJobHeader(
                    printerUri = ippUri,
                    jobName = jobName,
                    documentFormat = documentFormat,
                    copies = copies,
                    media = media,
                    colorMode = colorMode,
                    sides = sides,
                    printQuality = printQuality,
                    orientationEnum = orientationEnum,
                    requestId = requestIdCounter.incrementAndGet(),
                    majorVersion = 1,
                    minorVersion = 1
                )
                response = executeIppRaw(httpUrl, fallbackHeader, payloadFile, onProgress)
            }
            if (!response.isSuccess) {
                throw IOException("打印机拒绝任务: ${response.statusMessage} (0x${response.operationOrStatus.toString(16)})")
            }
            response
        }
    }

    suspend fun cancelJob(httpUrl: String, ippUri: String, remoteJobId: Int): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = IppCodec.buildCancelJobRequest(
                    printerUri = ippUri,
                    jobId = remoteJobId,
                    requestId = requestIdCounter.incrementAndGet()
                )
                val resp = executeIppRaw(httpUrl, req, null, null)
                if (!resp.isSuccess) {
                    throw IOException("取消失败: ${resp.statusMessage}")
                }
            }
        }

    private fun executeIppRaw(
        httpUrl: String,
        ippHeader: ByteArray,
        payloadFile: File?,
        onProgress: ((Float) -> Unit)?
    ): IppCodec.IppPacket {
        val totalLength = ippHeader.size.toLong() + (payloadFile?.length() ?: 0L)
        val body = object : RequestBody() {
            override fun contentType() = ippMediaType
            override fun contentLength() = totalLength
            override fun writeTo(sink: BufferedSink) {
                sink.write(ippHeader)
                var written = ippHeader.size.toLong()
                if (payloadFile != null) {
                    payloadFile.inputStream().use { input ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            sink.write(buffer, 0, read)
                            written += read
                            onProgress?.invoke((written.toFloat() / totalLength.coerceAtLeast(1L)).coerceIn(0f, 1f))
                        }
                    }
                }
                sink.flush()
            }
        }

        val request = Request.Builder()
            .url(httpUrl)
            .post(body)
            .header("Accept", "application/ipp")
            .header("User-Agent", "SmartPrint-Android/1.0")
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}: ${response.message}")
            }
            val bytes = response.body?.bytes() ?: throw IOException("IPP 响应为空")
            if (bytes.size < 8) throw IOException("无效 IPP 响应长度: ${bytes.size}")
            return IppCodec.decode(bytes)
        }
    }

    companion object {
        fun parseCapabilities(packet: IppCodec.IppPacket): PrinterCapabilities {
            val formats = packet.findStrings("document-format-supported").distinct()
            val media = packet.findStrings("media-supported").distinct()
            val sides = packet.findStrings("sides-supported")
            val colorModes = packet.findStrings("print-color-mode-supported")
            val colorSupportedFlag = packet.findFirstBool("color-supported")
            val supportsColor = colorSupportedFlag
                ?: colorModes.any { it.contains("color", ignoreCase = true) }
                ?: true
            val supportsDuplex = sides.any { it.startsWith("two-sided", ignoreCase = true) }

            val dpis = buildSet {
                packet.findResolutions("printer-resolution-supported").forEach { add(it.dpi) }
                packet.findResolutions("pwg-raster-document-resolution-supported").forEach { add(it.dpi) }
                packet.findResolutions("pclm-source-resolution-supported").forEach { add(it.dpi) }
                // Parse URF RS300-600
                packet.findStrings("urf-supported")
                    .filter { it.startsWith("RS") }
                    .forEach { rs ->
                        rs.removePrefix("RS").split('-').forEach { num ->
                            num.toIntOrNull()?.let { add(it) }
                        }
                    }
            }.filter { it in 72..2400 }.sorted().ifEmpty { listOf(300) }

            val defaultDpi = packet.findResolutions("printer-resolution-default").firstOrNull()?.dpi
                ?: if (300 in dpis) 300 else dpis.first()

            val markerNames = packet.findStrings("marker-names")
            val markerColors = packet.findStrings("marker-colors")
            val markerLevels = packet.findInts("marker-levels")
            val markers = markerNames.mapIndexed { idx, name ->
                InkMarker(
                    name = name,
                    colorHex = markerColors.getOrNull(idx)?.takeIf { it.startsWith("#") },
                    level = markerLevels.getOrNull(idx) ?: -1
                )
            }

            val deviceIdRaw = packet.findFirstString("printer-device-id")
            val parsed1284 = Ieee1284Parser.parse(deviceIdRaw)

            return PrinterCapabilities(
                supportedFormats = formats,
                supportedMedia = media,
                supportsColor = supportsColor,
                supportsDuplex = supportsDuplex,
                duplexCapabilityKnown = sides.isNotEmpty(),
                supportedDpis = dpis,
                defaultDpi = defaultDpi,
                markers = markers,
                printerState = packet.findFirstInt("printer-state") ?: 3,
                stateReasons = packet.findStrings("printer-state-reasons"),
                ieee1284DeviceId = deviceIdRaw,
                rawCommandSets = parsed1284?.commandSets.orEmpty(),
                location = packet.findFirstString("printer-location"),
                info = packet.findFirstString("printer-info"),
                firmwareOrMakeModel = packet.findFirstString("printer-make-and-model")
            )
        }
    }
}
