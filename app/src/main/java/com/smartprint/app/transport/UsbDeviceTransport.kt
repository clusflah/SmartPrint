package com.smartprint.app.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.smartprint.app.model.PrinterCapabilities
import com.smartprint.app.protocol.Ieee1284DeviceId
import com.smartprint.app.protocol.Ieee1284Parser
import com.smartprint.app.protocol.ipp.IppClient
import com.smartprint.app.protocol.ipp.IppCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Handles direct USB Host (OTG) printer communication:
 * 1. IEEE 1284 Device ID reading (GET_DEVICE_ID control transfer)
 * 2. IPP-over-USB (USB Class 7, Subclass 1, Protocol 4) HTTP/1.1 framing over Bulk endpoints
 * 3. Standard Raw Bulk streaming (PCL / PDF / PostScript)
 */
class UsbDeviceTransport(private val usbManager: UsbManager) {

    data class UsbPrinterEndpoints(
        val usbInterface: UsbInterface,
        val bulkOut: UsbEndpoint,
        val bulkIn: UsbEndpoint?,
        val isIppUsb: Boolean
    )

    data class UsbHttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: ByteArray
    ) {
        val isSuccessful: Boolean get() = statusCode in 200..299
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    /**
     * Generic HTTP/1.1 request over IPP-over-USB Bulk endpoints (used for eSCL AirScan over USB).
     */
    suspend fun executeHttpOverUsb(
        device: UsbDevice,
        method: String,
        path: String,
        contentType: String? = null,
        body: ByteArray? = null,
        timeoutMs: Long = 30_000L
    ): UsbHttpResponse = withContext(Dispatchers.IO) {
        if (!usbManager.hasPermission(device)) {
            throw IOException("缺少 USB 设备访问权限")
        }
        val endpoints = findPrinterEndpoints(device)
            ?: throw IOException("未找到 USB 打印/扫描接口")
        if (!endpoints.isIppUsb || endpoints.bulkIn == null) {
            throw IOException("当前 USB 设备不支持 IPP-over-USB / eSCL 协议")
        }
        val conn = usbManager.openDevice(device)
            ?: throw IOException("无法打开 USB 连接")

        try {
            if (!conn.claimInterface(endpoints.usbInterface, true)) {
                throw IOException("无法占用 USB 接口")
            }
            val normalizedPath = if (path.startsWith("/")) path else "/$path"
            val reqBytes = body ?: ByteArray(0)
            val httpHeaders = buildString {
                append("$method $normalizedPath HTTP/1.1\r\n")
                append("Host: localhost\r\n")
                if (contentType != null) append("Content-Type: $contentType\r\n")
                if (reqBytes.isNotEmpty() || method.equals("POST", ignoreCase = true)) {
                    append("Content-Length: ${reqBytes.size}\r\n")
                }
                append("Connection: close\r\n\r\n")
            }.toByteArray(StandardCharsets.US_ASCII)

            writeBulkAll(conn, endpoints.bulkOut, httpHeaders, httpHeaders.size)
            if (reqBytes.isNotEmpty()) {
                writeBulkAll(conn, endpoints.bulkOut, reqBytes, reqBytes.size)
            }

            val rawResponse = ByteArrayOutputStream()
            val readBuf = ByteArray(16 * 1024)
            var headerEndIdx = -1
            var expectedContentLength = -1
            var isChunked = false

            val startMs = System.currentTimeMillis()
            while (System.currentTimeMillis() - startMs < timeoutMs) {
                val n = conn.bulkTransfer(endpoints.bulkIn, readBuf, readBuf.size, 3000)
                if (n > 0) {
                    rawResponse.write(readBuf, 0, n)
                    val current = rawResponse.toByteArray()
                    if (headerEndIdx < 0) {
                        headerEndIdx = findHttpHeaderEnd(current)
                        if (headerEndIdx >= 0) {
                            val headerText = String(current, 0, headerEndIdx, StandardCharsets.US_ASCII)
                            expectedContentLength = parseContentLength(headerText)
                            isChunked = headerText.contains("transfer-encoding: chunked", ignoreCase = true)
                        }
                    }
                    if (headerEndIdx >= 0) {
                        val bodyLen = current.size - (headerEndIdx + 4)
                        if (expectedContentLength >= 0 && bodyLen >= expectedContentLength) break
                        if (isChunked && endsWithChunkedTerminator(current, headerEndIdx + 4)) break
                    }
                } else if (rawResponse.size() > 0 && headerEndIdx >= 0) {
                    break
                }
            }

            val allBytes = rawResponse.toByteArray()
            if (headerEndIdx < 0) {
                throw IOException("USB HTTP 响应超时或格式无效")
            }
            val headerBlock = String(allBytes, 0, headerEndIdx, StandardCharsets.US_ASCII)
            val lines = headerBlock.split("\r\n")
            val statusCode = lines.firstOrNull()
                ?.split(' ')
                ?.getOrNull(1)
                ?.toIntOrNull() ?: 500
            val headerMap = linkedMapOf<String, String>()
            lines.drop(1).forEach { line ->
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headerMap[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
                }
            }
            val rawBody = if (allBytes.size > headerEndIdx + 4) {
                allBytes.copyOfRange(headerEndIdx + 4, allBytes.size)
            } else ByteArray(0)
            val decodedBody = if (isChunked) decodeChunked(rawBody) else rawBody
            UsbHttpResponse(statusCode, headerMap, decodedBody)
        } finally {
            runCatching { conn.releaseInterface(endpoints.usbInterface) }
            conn.close()
        }
    }

    fun findPrinterEndpoints(device: UsbDevice): UsbPrinterEndpoints? {
        var fallbackRaw: UsbPrinterEndpoints? = null
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass != UsbConstants.USB_CLASS_PRINTER) continue

            var outEp: UsbEndpoint? = null
            var inEp: UsbEndpoint? = null
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) outEp = ep
                    if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) inEp = ep
                }
            }
            if (outEp != null) {
                // USB Print Class Protocol 4 = IPP-over-USB
                val isIppUsb = intf.interfaceSubclass == 1 && intf.interfaceProtocol == 4 && inEp != null
                val candidate = UsbPrinterEndpoints(intf, outEp, inEp, isIppUsb)
                if (isIppUsb) return candidate
                if (fallbackRaw == null) fallbackRaw = candidate
            }
        }
        return fallbackRaw
    }

    /**
     * Reads IEEE 1284 Device ID string via USB Printer Class control transfer (bRequest = 0x00).
     */
    suspend fun readIeee1284DeviceId(device: UsbDevice): Ieee1284DeviceId? = withContext(Dispatchers.IO) {
        if (!usbManager.hasPermission(device)) return@withContext null
        val endpoints = findPrinterEndpoints(device) ?: return@withContext null
        val conn = usbManager.openDevice(device) ?: return@withContext null
        try {
            conn.claimInterface(endpoints.usbInterface, true)
            val buffer = ByteArray(1024)
            // bmRequestType = 0xA1 (Dir IN | Class | Interface), bRequest = 0 (GET_DEVICE_ID)
            val wIndex = (endpoints.usbInterface.id shl 8) or (endpoints.usbInterface.alternateSetting and 0xFF)
            val len = conn.controlTransfer(0xA1, 0x00, 0, wIndex, buffer, buffer.size, 3000)
            if (len > 2) {
                val declaredLen = ((buffer[0].toInt() and 0xFF) shl 8) or (buffer[1].toInt() and 0xFF)
                val actualLen = (declaredLen - 2).coerceIn(0, len - 2)
                val idString = String(buffer, 2, actualLen, StandardCharsets.US_ASCII)
                Ieee1284Parser.parse(idString)
            } else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn.releaseInterface(endpoints.usbInterface) }
            conn.close()
        }
    }

    /**
     * Queries IPP-over-USB capabilities by sending an HTTP/1.1 POST /ipp/print over USB Bulk endpoints.
     */
    suspend fun queryIppUsbCapabilities(device: UsbDevice): Result<PrinterCapabilities> =
        withContext(Dispatchers.IO) {
            runCatching {
                val ippReq = IppCodec.buildGetPrinterAttributesRequest(
                    printerUri = "ipp://localhost/ipp/print",
                    requestId = 101
                )
                val respPacket = executeIppOverUsb(device, ippReq, null, null)
                IppClient.parseCapabilities(respPacket)
            }
        }

    suspend fun printViaIppUsb(
        device: UsbDevice,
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
            val ippHeader = IppCodec.buildPrintJobHeader(
                printerUri = "ipp://localhost/ipp/print",
                jobName = jobName,
                documentFormat = documentFormat,
                copies = copies,
                media = media,
                colorMode = colorMode,
                sides = sides,
                printQuality = printQuality,
                orientationEnum = orientationEnum,
                requestId = 102
            )
            val response = executeIppOverUsb(device, ippHeader, payloadFile, onProgress)
            if (!response.isSuccess) {
                throw IOException("USB IPP 打印机拒绝任务: ${response.statusMessage}")
            }
            response
        }
    }

    private fun executeIppOverUsb(
        device: UsbDevice,
        ippHeader: ByteArray,
        payloadFile: File?,
        onProgress: ((Float) -> Unit)?
    ): IppCodec.IppPacket {
        if (!usbManager.hasPermission(device)) {
            throw IOException("缺少 USB 打印机访问权限，请先点击授权")
        }
        val endpoints = findPrinterEndpoints(device)
            ?: throw IOException("未找到 USB 打印机通信接口")
        val bulkIn = endpoints.bulkIn
            ?: throw IOException("USB 打印机不支持双向 IPP-over-USB 通信")

        val conn = usbManager.openDevice(device)
            ?: throw IOException("无法打开 USB 设备连接")

        try {
            if (!conn.claimInterface(endpoints.usbInterface, true)) {
                throw IOException("无法占用 USB 打印接口")
            }

            val totalBodySize = ippHeader.size.toLong() + (payloadFile?.length() ?: 0L)
            val httpHeaders = buildString {
                append("POST /ipp/print HTTP/1.1\r\n")
                append("Host: localhost\r\n")
                append("Content-Type: application/ipp\r\n")
                append("Content-Length: $totalBodySize\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }.toByteArray(StandardCharsets.US_ASCII)

            writeBulkAll(conn, endpoints.bulkOut, httpHeaders, httpHeaders.size)
            writeBulkAll(conn, endpoints.bulkOut, ippHeader, ippHeader.size)

            var sent = ippHeader.size.toLong()
            if (payloadFile != null) {
                payloadFile.inputStream().use { input ->
                    val chunk = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(chunk)
                        if (read <= 0) break
                        writeBulkAll(conn, endpoints.bulkOut, chunk, read)
                        sent += read
                        onProgress?.invoke((sent.toFloat() / totalBodySize.coerceAtLeast(1L)).coerceIn(0f, 1f))
                    }
                }
            }

            // Read HTTP/1.1 response over Bulk IN
            val rawResponse = ByteArrayOutputStream()
            val readBuf = ByteArray(8192)
            var headerEndIdx = -1
            var expectedContentLength = -1
            var isChunked = false

            val startMs = System.currentTimeMillis()
            while (System.currentTimeMillis() - startMs < 20_000) {
                val n = conn.bulkTransfer(bulkIn, readBuf, readBuf.size, 3000)
                if (n > 0) {
                    rawResponse.write(readBuf, 0, n)
                    val current = rawResponse.toByteArray()
                    if (headerEndIdx < 0) {
                        headerEndIdx = findHttpHeaderEnd(current)
                        if (headerEndIdx >= 0) {
                            val headerText = String(current, 0, headerEndIdx, StandardCharsets.US_ASCII)
                            expectedContentLength = parseContentLength(headerText)
                            isChunked = headerText.contains("transfer-encoding: chunked", ignoreCase = true)
                        }
                    }
                    if (headerEndIdx >= 0) {
                        val bodyLen = current.size - (headerEndIdx + 4)
                        if (expectedContentLength >= 0 && bodyLen >= expectedContentLength) break
                        if (isChunked && endsWithChunkedTerminator(current, headerEndIdx + 4)) break
                    }
                } else if (rawResponse.size() > 0 && headerEndIdx >= 0) {
                    break
                }
            }

            val allBytes = rawResponse.toByteArray()
            if (headerEndIdx < 0 || allBytes.size <= headerEndIdx + 4) {
                throw IOException("USB IPP 响应不完整或超时")
            }
            val rawBody = allBytes.copyOfRange(headerEndIdx + 4, allBytes.size)
            val ippBody = if (isChunked) decodeChunked(rawBody) else rawBody
            return IppCodec.decode(ippBody)
        } finally {
            runCatching { conn.releaseInterface(endpoints.usbInterface) }
            conn.close()
        }
    }

    /**
     * Streams raw PDL payload (PCL 5e/3, PDF, etc.) directly to a USB printer via Bulk OUT.
     */
    suspend fun sendRawFile(
        device: UsbDevice,
        payloadFile: File,
        onProgress: (Float) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (!usbManager.hasPermission(device)) {
                throw IOException("缺少 USB 打印机访问权限，请先点击授权")
            }
            val endpoints = findPrinterEndpoints(device)
                ?: throw IOException("未找到可用的 USB 打印输出端点")
            val conn = usbManager.openDevice(device)
                ?: throw IOException("无法打开 USB 打印机连接")

            try {
                if (!conn.claimInterface(endpoints.usbInterface, true)) {
                    throw IOException("无法占用 USB 打印接口")
                }
                val total = payloadFile.length().coerceAtLeast(1L)
                var sent = 0L
                payloadFile.inputStream().use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        writeBulkAll(conn, endpoints.bulkOut, buffer, read)
                        sent += read
                        onProgress((sent.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            } finally {
                runCatching { conn.releaseInterface(endpoints.usbInterface) }
                conn.close()
            }
        }
    }

    private fun writeBulkAll(
        conn: android.hardware.usb.UsbDeviceConnection,
        endpoint: UsbEndpoint,
        data: ByteArray,
        length: Int
    ) {
        var offset = 0
        while (offset < length) {
            val chunkSize = (length - offset).coerceAtMost(16 * 1024)
            val slice = if (offset == 0 && chunkSize == data.size) data else data.copyOfRange(offset, offset + chunkSize)
            val written = conn.bulkTransfer(endpoint, slice, chunkSize, 15_000)
            if (written < 0) {
                throw IOException("USB 数据传输中断 (offset=$offset/$length)")
            }
            offset += written
        }
    }

    private fun findHttpHeaderEnd(bytes: ByteArray): Int {
        for (i in 0 until bytes.size - 3) {
            if (bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) return i
        }
        return -1
    }

    private fun parseContentLength(headerText: String): Int {
        val line = headerText.lines().firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            ?: return -1
        return line.substringAfter(':').trim().toIntOrNull() ?: -1
    }

    private fun endsWithChunkedTerminator(bytes: ByteArray, start: Int): Boolean {
        if (bytes.size - start < 5) return false
        val tail = String(bytes, (bytes.size - 7).coerceAtLeast(start), (bytes.size - (bytes.size - 7).coerceAtLeast(start)), StandardCharsets.US_ASCII)
        return tail.contains("0\r\n\r\n")
    }

    private fun decodeChunked(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var pos = 0
        while (pos < data.size) {
            var lineEnd = -1
            for (i in pos until data.size - 1) {
                if (data[i] == '\r'.code.toByte() && data[i + 1] == '\n'.code.toByte()) {
                    lineEnd = i
                    break
                }
            }
            if (lineEnd < 0) break
            val sizeHex = String(data, pos, lineEnd - pos, StandardCharsets.US_ASCII)
                .substringBefore(';').trim()
            val chunkSize = sizeHex.toIntOrNull(16) ?: break
            pos = lineEnd + 2
            if (chunkSize == 0) break
            val safeSize = chunkSize.coerceAtMost(data.size - pos)
            out.write(data, pos, safeSize)
            pos += safeSize + 2
        }
        return out.toByteArray()
    }
}
