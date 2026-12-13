package com.smartprint.app.scanner

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * JNI bridge to native Linux usbdevfs Isochronous UVC streaming engine (libsmartprint_uvc.so).
 */
object UvcNativeBridge {
    private var loaded = false

    init {
        runCatching {
            System.loadLibrary("smartprint_uvc")
            loaded = true
        }.onFailure {
            Log.e("UvcNativeBridge", "Failed to load libsmartprint_uvc.so", it)
        }
    }

    val isAvailable: Boolean get() = loaded

    interface FrameCallback {
        @Suppress("unused")
        fun onMjpegFrame(jpegBytes: ByteArray)
    }

    external fun nativeSetInterface(fd: Int, interfaceNumber: Int, altSetting: Int): Int

    external fun nativeStartIsoStream(
        fd: Int,
        interfaceNumber: Int,
        altSetting: Int,
        endpointAddress: Int,
        maxPacketSize: Int,
        callback: FrameCallback
    ): Int

    external fun nativeStopIsoStream()
}

/**
 * Direct USB UVC Document Camera (高拍仪) streaming engine.
 * Supports UVC 1.1/1.5 Probe/Commit negotiation and both Isochronous (JNI usbdevfs) & Bulk MJPEG streams.
 */
class UvcCameraEngine(private val usbManager: UsbManager) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var streamJob: Job? = null
    private var activeConn: UsbDeviceConnection? = null
    private var claimedVsInterface: UsbInterface? = null

    private val latestJpegRef = AtomicReference<ByteArray?>(null)

    fun latestJpegFrame(): ByteArray? = latestJpegRef.get()

    fun inspectConfig(device: UsbDevice): UvcDescriptorParser.UvcConfig? {
        if (!usbManager.hasPermission(device)) return null
        val conn = usbManager.openDevice(device) ?: return null
        return try {
            UvcDescriptorParser.parse(conn.rawDescriptors)
        } finally {
            conn.close()
        }
    }

    fun startStreaming(
        device: UsbDevice,
        desiredFrame: UvcDescriptorParser.UvcFrameOption?,
        onFrame: (ByteArray) -> Unit,
        onError: (String) -> Unit
    ) {
        stopStreaming()
        streamJob = scope.launch {
            try {
                if (!usbManager.hasPermission(device)) {
                    throw IOException("请先授权访问 USB 高拍仪设备")
                }
                val conn = usbManager.openDevice(device)
                    ?: throw IOException("无法打开 USB 高拍仪连接")
                activeConn = conn

                val config = UvcDescriptorParser.parse(conn.rawDescriptors)
                    ?: throw IOException("未解析到标准 UVC MJPEG 视频流（该设备可能不是免驱 UVC 高拍仪）")

                val frame = desiredFrame ?: config.pickBestDocumentFrame()
                    ?: throw IOException("高拍仪未提供兼容的 MJPEG 分辨率")

                // Claim Video Streaming interface (alt 0 first for probe/commit)
                val vsIntf = findUsbInterface(device, config.streamingInterfaceNumber, 0)
                    ?: findUsbInterface(device, config.streamingInterfaceNumber, -1)
                    ?: throw IOException("未找到 UVC 视频流接口")

                if (!conn.claimInterface(vsIntf, true)) {
                    throw IOException("无法占用高拍仪视频流接口")
                }
                claimedVsInterface = vsIntf

                // Negotiate VS_PROBE_CONTROL & VS_COMMIT_CONTROL (UVC 1.1 26-byte block)
                val maxPayload = negotiateProbeCommit(conn, config.streamingInterfaceNumber, frame)
                val alt = config.pickAltForPayload(maxPayload)
                    ?: throw IOException("未找到可用的高拍仪视频传输端点")

                Log.i(TAG, "Starting UVC stream ${frame.label} via ${if (alt.isBulk) "BULK" else "ISO"} alt=${alt.altSetting} ep=0x${alt.endpointAddress.toString(16)} maxPkt=${alt.maxPacketSize}")

                if (alt.isBulk) {
                    runBulkLoop(conn, device, alt, onFrame)
                } else {
                    if (!UvcNativeBridge.isAvailable) {
                        throw IOException("原生 UVC 引擎未能加载")
                    }
                    val rc = UvcNativeBridge.nativeStartIsoStream(
                        fd = conn.fileDescriptor,
                        interfaceNumber = alt.interfaceNumber,
                        altSetting = alt.altSetting,
                        endpointAddress = alt.endpointAddress,
                        maxPacketSize = alt.maxPacketSize,
                        callback = object : UvcNativeBridge.FrameCallback {
                            override fun onMjpegFrame(jpegBytes: ByteArray) {
                                latestJpegRef.set(jpegBytes)
                                onFrame(jpegBytes)
                            }
                        }
                    )
                    if (rc < 0 && isActive) {
                        throw IOException("高拍仪视频流启动失败 (code=$rc)，请检查 OTG 供电或换低分辨率重试")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "UVC stream error", e)
                if (isActive) {
                    onError(e.message ?: "高拍仪连接异常")
                }
            } finally {
                releaseInternal()
            }
        }
    }

    fun stopStreaming() {
        UvcNativeBridge.nativeStopIsoStream()
        streamJob?.cancel()
        streamJob = null
        releaseInternal()
    }

    private fun releaseInternal() {
        val conn = activeConn
        val intf = claimedVsInterface
        activeConn = null
        claimedVsInterface = null
        if (conn != null) {
            if (intf != null) runCatching { conn.releaseInterface(intf) }
            runCatching { conn.close() }
        }
    }

    /**
     * Standard UVC 1.1 VS_PROBE_CONTROL (SET_CUR -> GET_CUR) + VS_COMMIT_CONTROL (SET_CUR).
     * Returns negotiated dwMaxPayloadTransferSize.
     */
    private fun negotiateProbeCommit(
        conn: UsbDeviceConnection,
        streamingIntf: Int,
        frame: UvcDescriptorParser.UvcFrameOption
    ): Int {
        val probe = ByteArray(26)
        // bmHint = 0x0001 (dwFrameInterval)
        probe[0] = 0x01
        probe[1] = 0x00
        // bFormatIndex, bFrameIndex
        probe[2] = frame.formatIndex.toByte()
        probe[3] = frame.frameIndex.toByte()
        // dwFrameInterval (LE32)
        val interval = frame.defaultFrameInterval
        probe[4] = (interval and 0xFF).toByte()
        probe[5] = ((interval ushr 8) and 0xFF).toByte()
        probe[6] = ((interval ushr 16) and 0xFF).toByte()
        probe[7] = ((interval ushr 24) and 0xFF).toByte()

        // bmRequestType: Host->Device Class Interface = 0x21, Device->Host Class Interface = 0xA1
        // bRequest: SET_CUR = 0x01, GET_CUR = 0x81
        // wValue: VS_PROBE_CONTROL = 0x0100, VS_COMMIT_CONTROL = 0x0200
        conn.controlTransfer(0x21, 0x01, 0x0100, streamingIntf, probe, probe.size, 2000)

        val negotiated = ByteArray(26)
        val got = conn.controlTransfer(0xA1, 0x81, 0x0100, streamingIntf, negotiated, negotiated.size, 2000)
        val commitBuf = if (got >= 26) negotiated else probe

        val commitRes = conn.controlTransfer(0x21, 0x01, 0x0200, streamingIntf, commitBuf, commitBuf.size, 2000)
        if (commitRes < 0) {
            // Try 34-byte UVC 1.5 structure as fallback
            val probe15 = ByteArray(34).also { commitBuf.copyInto(it) }
            conn.controlTransfer(0x21, 0x01, 0x0100, streamingIntf, probe15, probe15.size, 2000)
            conn.controlTransfer(0xA1, 0x81, 0x0100, streamingIntf, probe15, probe15.size, 2000)
            conn.controlTransfer(0x21, 0x01, 0x0200, streamingIntf, probe15, probe15.size, 2000)
        }

        // dwMaxPayloadTransferSize is at offset 22..25 (LE32)
        return (commitBuf[22].toInt() and 0xFF) or
            ((commitBuf[23].toInt() and 0xFF) shl 8) or
            ((commitBuf[24].toInt() and 0xFF) shl 16) or
            ((commitBuf[25].toInt() and 0xFF) shl 24)
    }

    private fun runBulkLoop(
        conn: UsbDeviceConnection,
        device: UsbDevice,
        alt: UvcDescriptorParser.UvcStreamingAlt,
        onFrame: (ByteArray) -> Unit
    ) {
        val intf = findUsbInterface(device, alt.interfaceNumber, alt.altSetting)
            ?: findUsbInterface(device, alt.interfaceNumber, -1)
            ?: throw IOException("未找到 Bulk 视频端点")
        var bulkIn: android.hardware.usb.UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.address == alt.endpointAddress && ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                bulkIn = ep
                break
            }
        }
        val ep = bulkIn ?: throw IOException("未找到匹配的高拍仪 Bulk IN 端点")

        val readBuf = ByteArray(16 * 1024)
        val frameBaos = ByteArrayOutputStream(256 * 1024)
        var lastFid = -1

        while (streamJob?.isActive == true) {
            val n = conn.bulkTransfer(ep, readBuf, readBuf.size, 1000)
            if (n <= 2) continue
            val hdrLen = readBuf[0].toInt() and 0xFF
            val flags = readBuf[1].toInt() and 0xFF
            if (hdrLen in 2..n) {
                val fid = flags and 0x01
                val eof = (flags and 0x02) != 0
                if (lastFid != -1 && fid != lastFid && frameBaos.size() > 256) {
                    val data = frameBaos.toByteArray()
                    if (data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte()) {
                        latestJpegRef.set(data)
                        onFrame(data)
                    }
                    frameBaos.reset()
                }
                lastFid = fid
                frameBaos.write(readBuf, hdrLen, n - hdrLen)
                if (eof && frameBaos.size() > 256) {
                    val data = frameBaos.toByteArray()
                    if (data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte()) {
                        latestJpegRef.set(data)
                        onFrame(data)
                    }
                    frameBaos.reset()
                }
            }
        }
    }

    private fun findUsbInterface(device: UsbDevice, interfaceNumber: Int, altSetting: Int): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.id == interfaceNumber && (altSetting < 0 || intf.alternateSetting == altSetting)) {
                return intf
            }
        }
        return null
    }

    companion object {
        private const val TAG = "UvcCameraEngine"
    }
}
