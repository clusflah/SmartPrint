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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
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

        @Suppress("unused")
        fun onStreamHealth(completeFrames: Int, incompleteFrames: Int, droppedPackets: Int) {}

        @Suppress("unused")
        fun onStreamDiagnostics(diagLine: String) {}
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
 * Pure-Kotlin UVC 1.1/1.5 Bulk MJPEG frame assembler (Section 2.4.3.2 compliant).
 * Properly distinguishes the first chunk of a Bulk Payload Transfer (carries 2..12B UVC header)
 * from subsequent 16 KB continuation chunks (pure JPEG payload, NO UVC header), defers EOF
 * flush until the active Bulk Payload Transfer actually ends (short packet, ZLP, or reaching
 * dwMaxPayloadTransferSize), and supports non-standard Sonix firmware that omits EOF or streams
 * raw FF D8..FF D9 frames.
 */
internal class UvcBulkFrameAssembler(
    private val maxPayloadTransferSize: Int,
    private val endpointMaxPacketSize: Int,
    private val readBufferSize: Int,
    private val maxFrameBytes: Int = 6 * 1024 * 1024,
    private val onCompleteFrame: (ByteArray) -> Unit
) {
    private val frameBaos = ByteArrayOutputStream(256 * 1024)
    private var inPayloadTransfer = false
    private var payloadBytesReceived = 0
    private var pendingEof = false
    private var lastFid = -1
    private var frameError = false

    var allowMissingEoiFallback: Boolean = false
    var completeFrames: Int = 0
        private set
    var totalCompleteEver: Int = 0
        private set
    var incompleteFrames: Int = 0
        private set
    var errPackets: Int = 0
        private set
    var lastRawBytes: Int = 0
        private set

    fun resetWindowCounters() {
        completeFrames = 0
        incompleteFrames = 0
        errPackets = 0
    }

    fun feedChunk(buf: ByteArray, length: Int) {
        if (length < 0) return
        if (length == 0) {
            // ZLP terminates the current Bulk Payload Transfer
            finishPayloadTransfer()
            return
        }

        var dataOffset = 0

        if (!inPayloadTransfer) {
            val isRawJpegStart = length >= 2 && buf[0] == 0xFF.toByte() && buf[1] == 0xD8.toByte()
            val hdrLen = buf[0].toInt() and 0xFF
            val flags = if (length >= 2) buf[1].toInt() and 0xFF else 0
            val looksLikeUvcHeader = !isRawJpegStart &&
                hdrLen in 2..12 &&
                hdrLen <= length &&
                (flags and 0x80) != 0

            pendingEof = false
            if (looksLikeUvcHeader) {
                val fid = flags and 0x01
                pendingEof = (flags and 0x02) != 0
                val err = (flags and 0x40) != 0

                if (lastFid != -1 && fid != lastFid) {
                    flushCurrentFrame(allowFallback = allowMissingEoiFallback)
                    frameBaos.reset()
                    frameError = false
                }
                lastFid = fid

                if (err) {
                    errPackets++
                    frameError = true
                }
                dataOffset = hdrLen
            } else if (isRawJpegStart && frameBaos.size() > 0) {
                flushCurrentFrame(allowFallback = allowMissingEoiFallback)
                frameBaos.reset()
                frameError = false
            }

            inPayloadTransfer = true
            payloadBytesReceived = length
        } else {
            // Continuation chunk of the same Bulk Payload Transfer: pure JPEG payload, NO UVC header
            payloadBytesReceived += length
        }

        val payloadLen = length - dataOffset
        if (!frameError && payloadLen > 0) {
            if (frameBaos.size() + payloadLen <= maxFrameBytes) {
                frameBaos.write(buf, dataOffset, payloadLen)
            } else {
                frameError = true
            }
        }

        // Determine whether this Bulk Payload Transfer has ended
        val reachedMaxPayload = maxPayloadTransferSize > 0 && payloadBytesReceived >= maxPayloadTransferSize
        val isShortTransfer = length < readBufferSize ||
            (endpointMaxPacketSize > 0 && (length % endpointMaxPacketSize) != 0)
        if (reachedMaxPayload || isShortTransfer) {
            finishPayloadTransfer()
        }
    }

    private fun finishPayloadTransfer() {
        val hadEof = pendingEof
        inPayloadTransfer = false
        payloadBytesReceived = 0
        pendingEof = false

        if (hadEof) {
            flushCurrentFrame(allowFallback = allowMissingEoiFallback)
            frameBaos.reset()
            frameError = false
        } else if (!frameError && frameBaos.size() >= 256) {
            // Fallback for Sonix Bulk firmware that omits EOF bit: check if accumulated frame ends with FF D9
            val raw = frameBaos.toByteArray()
            val trimmed = UvcCameraEngine.trimCompleteJpegOrNull(raw)
            if (trimmed != null) {
                lastRawBytes = raw.size
                completeFrames++
                totalCompleteEver++
                onCompleteFrame(UvcCameraEngine.injectMjpegDhtIfNeeded(trimmed))
                frameBaos.reset()
                frameError = false
            }
        }
    }

    private fun flushCurrentFrame(allowFallback: Boolean) {
        if (frameBaos.size() >= 64) {
            lastRawBytes = frameBaos.size()
        }
        if (frameError || frameBaos.size() < 256) {
            if (frameBaos.size() >= 64) incompleteFrames++
            return
        }
        val raw = frameBaos.toByteArray()
        val trimmed = UvcCameraEngine.trimCompleteJpegOrNull(raw)
        if (trimmed != null) {
            completeFrames++
            totalCompleteEver++
            onCompleteFrame(UvcCameraEngine.injectMjpegDhtIfNeeded(trimmed))
        } else if (allowFallback && raw.size >= 10240 && raw[0] == 0xFF.toByte() && raw[1] == 0xD8.toByte()) {
            val patched = raw + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
            completeFrames++
            totalCompleteEver++
            onCompleteFrame(UvcCameraEngine.injectMjpegDhtIfNeeded(patched))
        } else {
            incompleteFrames++
        }
    }
}

/**
 * Direct USB UVC Document Camera (高拍仪) streaming engine.
 * Supports UVC 1.1/1.5 Probe/Commit negotiation and both Isochronous (JNI usbdevfs) & Bulk MJPEG streams.
 */
class UvcCameraEngine(private val usbManager: UsbManager) {

    private data class ProbeCommitResult(
        val maxVideoFrameSize: Int,
        val maxPayloadTransferSize: Int
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val streamMutex = Mutex()
    private val jobLock = Any()
    private var streamJob: Job? = null
    @Volatile
    private var activeDeviceId: Int? = null
    private val configCache = ConcurrentHashMap<Int, UvcDescriptorParser.UvcConfig>()

    private val latestJpegRef = AtomicReference<ByteArray?>(null)

    fun latestJpegFrame(): ByteArray? = latestJpegRef.get()

    fun inspectConfig(device: UsbDevice): UvcDescriptorParser.UvcConfig? {
        if (!usbManager.hasPermission(device)) {
            configCache.remove(device.deviceId)
            return null
        }
        // Avoid re-opening USB device while it is actively streaming on the same deviceId
        val isStreamingThisDevice = activeDeviceId == device.deviceId &&
            synchronized(jobLock) { streamJob?.isActive == true }
        if (isStreamingThisDevice) {
            configCache[device.deviceId]?.let { return it }
        }
        val conn = usbManager.openDevice(device) ?: return configCache[device.deviceId]
        return try {
            val parsed = UvcDescriptorParser.parse(conn.rawDescriptors)
            if (parsed != null) {
                configCache[device.deviceId] = parsed
            }
            parsed
        } finally {
            conn.close()
        }
    }

    fun startStreaming(
        device: UsbDevice,
        desiredFrame: UvcDescriptorParser.UvcFrameOption?,
        onFrame: (ByteArray) -> Unit,
        onError: (String) -> Unit,
        onHealthWarning: (String?) -> Unit = {},
        onDiagnostics: (String) -> Unit = {}
    ) {
        val prevJob: Job?
        synchronized(jobLock) {
            prevJob = streamJob
            prevJob?.cancel()
            UvcNativeBridge.nativeStopIsoStream()
            streamJob = scope.launch {
                // Ensure the previous coroutine finishes releasing its USB handle and native loop before locking
                prevJob?.cancelAndJoin()
                if (!isActive) return@launch
                streamMutex.withLock {
                    if (!isActive) return@withLock
                    var localConn: UsbDeviceConnection? = null
                    var localVsIntf: UsbInterface? = null
                    try {
                        if (!usbManager.hasPermission(device)) {
                            throw IOException("请先授权访问 USB 高拍仪设备")
                        }
                        val conn = usbManager.openDevice(device)
                            ?: throw IOException("无法打开 USB 高拍仪连接")
                        localConn = conn
                        activeDeviceId = device.deviceId
                        latestJpegRef.set(null)

                        val config = UvcDescriptorParser.parse(conn.rawDescriptors)
                            ?: throw IOException("未解析到标准 UVC MJPEG 视频流（该设备可能不是免驱 UVC 高拍仪）")
                        configCache[device.deviceId] = config

                        val frame = desiredFrame ?: config.pickBestDocumentFrame()
                            ?: throw IOException("高拍仪未提供兼容的 MJPEG 分辨率")

                        // Claim Video Streaming interface (alt 0 first for probe/commit)
                        val vsIntf = findUsbInterface(device, config.streamingInterfaceNumber, 0)
                            ?: findUsbInterface(device, config.streamingInterfaceNumber, -1)
                            ?: throw IOException("未找到 UVC 视频流接口")

                        if (!conn.claimInterface(vsIntf, true)) {
                            throw IOException("无法占用高拍仪视频流接口")
                        }
                        localVsIntf = vsIntf

                        // Negotiate VS_PROBE_CONTROL & VS_COMMIT_CONTROL (UVC 1.1 / 1.5 fallback)
                        val negotiated = negotiateProbeCommit(conn, config.streamingInterfaceNumber, frame)
                        val maxPayload = negotiated.maxPayloadTransferSize
                        if (maxPayload <= 0) {
                            Log.w(TAG, "Negotiated maxPayloadTransferSize=$maxPayload; selecting balanced alt setting")
                        }
                        val alt = config.pickAltForPayload(maxPayload)
                            ?: throw IOException("未找到可用的高拍仪视频传输端点")

                        val modeStr = if (alt.isBulk) "BULK" else "ISO"
                        onDiagnostics(
                            "$modeStr alt=${alt.altSetting} ep=0x${alt.endpointAddress.toString(16)} " +
                                "maxPkt=${alt.maxPacketSize} payload=$maxPayload | starting..."
                        )

                        val allAltsLog = config.streamingAlts.joinToString {
                            "alt=${it.altSetting}(${if (it.isBulk) "BULK" else "ISO"}:${it.maxPacketSize})"
                        }
                        Log.i(
                            TAG,
                            "UVC negotiated ${frame.label}: maxFrame=${negotiated.maxVideoFrameSize} " +
                                "maxPayload=$maxPayload -> selected alt=${alt.altSetting} " +
                                "($modeStr ep=0x${alt.endpointAddress.toString(16)} maxPkt=${alt.maxPacketSize}), candidates=[$allAltsLog]"
                        )

                        if (alt.isBulk) {
                            runBulkLoop(
                                conn = conn,
                                device = device,
                                alt = alt,
                                maxPayloadTransferSize = maxPayload,
                                isStillActive = { isActive },
                                onFrame = onFrame,
                                onHealthWarning = onHealthWarning,
                                onDiagnostics = onDiagnostics
                            )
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

                                    override fun onStreamHealth(
                                        completeFrames: Int,
                                        incompleteFrames: Int,
                                        droppedPackets: Int
                                    ) {
                                        if (completeFrames == 0 && (incompleteFrames > 0 || droppedPackets > 10)) {
                                            onHealthWarning("检测到 OTG 视频丢包 (残帧=$incompleteFrames, 丢包=$droppedPackets)，建议切换较低分辨率或使用带供电 OTG 线")
                                        } else if (completeFrames > 0) {
                                            onHealthWarning(null)
                                        }
                                    }

                                    override fun onStreamDiagnostics(diagLine: String) {
                                        onDiagnostics(diagLine)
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
                        if (activeDeviceId == device.deviceId) {
                            activeDeviceId = null
                        }
                        if (localConn != null) {
                            if (localVsIntf != null) runCatching { localConn.releaseInterface(localVsIntf) }
                            runCatching { localConn.close() }
                        }
                    }
                }
            }
        }
    }

    fun stopStreaming() {
        val job: Job?
        synchronized(jobLock) {
            job = streamJob
            streamJob = null
        }
        activeDeviceId = null
        UvcNativeBridge.nativeStopIsoStream()
        job?.cancel()
    }

    /**
     * Standard UVC 1.1/1.5 VS_PROBE_CONTROL (SET_CUR -> GET_CUR) + VS_COMMIT_CONTROL (SET_CUR).
     * Returns negotiated dwMaxVideoFrameSize & dwMaxPayloadTransferSize.
     */
    private fun negotiateProbeCommit(
        conn: UsbDeviceConnection,
        streamingIntf: Int,
        frame: UvcDescriptorParser.UvcFrameOption
    ): ProbeCommitResult {
        val probe = ByteArray(26)
        probe[0] = 0x01
        probe[1] = 0x00
        probe[2] = frame.formatIndex.toByte()
        probe[3] = frame.frameIndex.toByte()
        val interval = frame.defaultFrameInterval
        probe[4] = (interval and 0xFF).toByte()
        probe[5] = ((interval ushr 8) and 0xFF).toByte()
        probe[6] = ((interval ushr 16) and 0xFF).toByte()
        probe[7] = ((interval ushr 24) and 0xFF).toByte()

        val setProbe11 = conn.controlTransfer(0x21, 0x01, 0x0100, streamingIntf, probe, probe.size, 2000)

        val negotiated = ByteArray(26)
        val got11 = conn.controlTransfer(0xA1, 0x81, 0x0100, streamingIntf, negotiated, negotiated.size, 2000)
        val commitBuf = if (got11 >= 26) negotiated else probe

        val commitRes = conn.controlTransfer(0x21, 0x01, 0x0200, streamingIntf, commitBuf, commitBuf.size, 2000)
        var finalBuf = commitBuf

        if (commitRes < 0 || setProbe11 < 0) {
            val probe15 = ByteArray(34).also { commitBuf.copyInto(it) }
            val set15 = conn.controlTransfer(0x21, 0x01, 0x0100, streamingIntf, probe15, probe15.size, 2000)
            val got15 = conn.controlTransfer(0xA1, 0x81, 0x0100, streamingIntf, probe15, probe15.size, 2000)
            val commit15 = conn.controlTransfer(0x21, 0x01, 0x0200, streamingIntf, probe15, probe15.size, 2000)
            Log.i(TAG, "UVC 1.5 fallback: set15=$set15 got15=$got15 commit15=$commit15")
            if (got15 >= 26 || commit15 >= 0) {
                finalBuf = probe15
            }
        }

        val maxVideoFrame = (finalBuf[18].toInt() and 0xFF) or
            ((finalBuf[19].toInt() and 0xFF) shl 8) or
            ((finalBuf[20].toInt() and 0xFF) shl 16) or
            ((finalBuf[21].toInt() and 0xFF) shl 24)
        val maxPayload = (finalBuf[22].toInt() and 0xFF) or
            ((finalBuf[23].toInt() and 0xFF) shl 8) or
            ((finalBuf[24].toInt() and 0xFF) shl 16) or
            ((finalBuf[25].toInt() and 0xFF) shl 24)
        Log.i(TAG, "negotiateProbeCommit: set11=$setProbe11 got11=$got11 commit11=$commitRes maxFrame=$maxVideoFrame maxPayload=$maxPayload")
        return ProbeCommitResult(maxVideoFrame, maxPayload)
    }

    private fun runBulkLoop(
        conn: UsbDeviceConnection,
        device: UsbDevice,
        alt: UvcDescriptorParser.UvcStreamingAlt,
        maxPayloadTransferSize: Int,
        isStillActive: () -> Boolean,
        onFrame: (ByteArray) -> Unit,
        onHealthWarning: (String?) -> Unit,
        onDiagnostics: (String) -> Unit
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

        // Align read buffer to 16 KB (Android UsbDeviceConnection.bulkTransfer reliable chunk limit)
        val readBufSize = 16 * 1024
        val readBuf = ByteArray(readBufSize)
        val assembler = UvcBulkFrameAssembler(
            maxPayloadTransferSize = maxPayloadTransferSize,
            endpointMaxPacketSize = ep.maxPacketSize,
            readBufferSize = readBufSize
        ) { jpeg ->
            latestJpegRef.set(jpeg)
            onFrame(jpeg)
        }

        var rxChunks = 0
        var timeouts = 0
        val streamStartMs = System.currentTimeMillis()
        var lastStatMs = streamStartMs

        while (isStillActive()) {
            val n = conn.bulkTransfer(ep, readBuf, readBuf.size, 1000)
            if (n < 0) {
                timeouts++
            } else {
                rxChunks++
                assembler.feedChunk(readBuf, n)
            }

            val now = System.currentTimeMillis()
            if (now - lastStatMs >= 1800L) {
                if (!assembler.allowMissingEoiFallback &&
                    now - streamStartMs >= 2000L &&
                    assembler.totalCompleteEver == 0 &&
                    assembler.incompleteFrames > 0
                ) {
                    assembler.allowMissingEoiFallback = true
                    Log.w(TAG, "Enabling Bulk missing-EOI fallback after 2s with 0 complete frames")
                }

                val ok = assembler.completeFrames
                val inc = assembler.incompleteFrames
                val err = assembler.errPackets
                val lastB = assembler.lastRawBytes
                val fbStr = if (assembler.allowMissingEoiFallback) " fb=1" else ""
                val diag = "BULK alt=${alt.altSetting} ep=0x${alt.endpointAddress.toString(16)} " +
                    "maxPkt=${ep.maxPacketSize} payload=$maxPayloadTransferSize | " +
                    "pkts=$rxChunks ok=$ok inc=$inc err=$err to=$timeouts last=${lastB}B$fbStr"
                Log.i(TAG, "UVC diag: $diag")
                onDiagnostics(diag)

                if (ok == 0 && (inc > 0 || err > 0 || timeouts > 0)) {
                    onHealthWarning("高拍仪 Bulk 流异常 (残帧=$inc, 超时=$timeouts)，建议切换分辨率或检查 OTG 连接")
                } else if (ok > 0) {
                    onHealthWarning(null)
                }

                rxChunks = 0
                timeouts = 0
                assembler.resetWindowCounters()
                lastStatMs = now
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

        internal fun trimCompleteJpegOrNull(raw: ByteArray): ByteArray? {
            if (raw.size < 256) return null
            if (raw[0] != 0xFF.toByte() || raw[1] != 0xD8.toByte()) return null
            val minSearchPos = if (raw.size > 514) raw.size - 514 else 2
            var pos = raw.size - 1
            while (pos > minSearchPos) {
                if (raw[pos] == 0xD9.toByte() && raw[pos - 1] == 0xFF.toByte()) {
                    val end = pos + 1
                    return if (end == raw.size) raw else raw.copyOf(end)
                }
                pos--
            }
            return null
        }

        internal fun injectMjpegDhtIfNeeded(raw: ByteArray): ByteArray {
            var hasDht = false
            var sosOffset = -1
            var i = 2
            while (i + 1 < raw.size) {
                if (raw[i] != 0xFF.toByte()) {
                    i++
                    continue
                }
                while (i + 1 < raw.size && raw[i + 1] == 0xFF.toByte()) {
                    i++
                }
                if (i + 1 >= raw.size) break
                val marker = raw[i + 1].toInt() and 0xFF
                if (marker == 0x00) {
                    i += 2
                    continue
                }
                if (marker == 0xC4) {
                    hasDht = true
                    break
                }
                if (marker == 0xDA) {
                    sosOffset = i
                    break
                }
                if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || (marker in 0xD0..0xD7)) {
                    i += 2
                    continue
                }
                if (i + 3 >= raw.size) break
                val segLen = ((raw[i + 2].toInt() and 0xFF) shl 8) or (raw[i + 3].toInt() and 0xFF)
                if (segLen < 2 || i + 2 + segLen > raw.size) break
                i += 2 + segLen
            }
            if (hasDht || sosOffset <= 2) return raw
            val out = ByteArray(raw.size + MJPEG_DHT.size)
            System.arraycopy(raw, 0, out, 0, sosOffset)
            System.arraycopy(MJPEG_DHT, 0, out, sosOffset, MJPEG_DHT.size)
            System.arraycopy(raw, sosOffset, out, sosOffset + MJPEG_DHT.size, raw.size - sosOffset)
            return out
        }

        private val MJPEG_DHT = byteArrayOf(
            0xFF.toByte(), 0xC4.toByte(), 0x01, 0xA2.toByte(),
            0x00, 0x00, 0x01, 0x05, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B,
            0x01, 0x00, 0x03, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B,
            0x10, 0x00, 0x02, 0x01, 0x03, 0x03, 0x02, 0x04, 0x03, 0x05, 0x05, 0x04, 0x04, 0x00, 0x00, 0x01, 0x7D,
            0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
            0x22, 0x71, 0x14, 0x32, 0x81.toByte(), 0x91.toByte(), 0xA1.toByte(), 0x08, 0x23, 0x42, 0xB1.toByte(), 0xC1.toByte(), 0x15, 0x52, 0xD1.toByte(), 0xF0.toByte(),
            0x24, 0x33, 0x62, 0x72, 0x82.toByte(), 0x09, 0x0A, 0x16, 0x17, 0x18, 0x19, 0x1A, 0x25, 0x26, 0x27, 0x28,
            0x29, 0x2A, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
            0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
            0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x83.toByte(), 0x84.toByte(), 0x85.toByte(), 0x86.toByte(), 0x87.toByte(), 0x88.toByte(), 0x89.toByte(),
            0x8A.toByte(), 0x92.toByte(), 0x93.toByte(), 0x94.toByte(), 0x95.toByte(), 0x96.toByte(), 0x97.toByte(), 0x98.toByte(), 0x99.toByte(), 0x9A.toByte(), 0xA2.toByte(), 0xA3.toByte(), 0xA4.toByte(), 0xA5.toByte(), 0xA6.toByte(), 0xA7.toByte(),
            0xA8.toByte(), 0xA9.toByte(), 0xAA.toByte(), 0xB2.toByte(), 0xB3.toByte(), 0xB4.toByte(), 0xB5.toByte(), 0xB6.toByte(), 0xB7.toByte(), 0xB8.toByte(), 0xB9.toByte(), 0xBA.toByte(), 0xC2.toByte(), 0xC3.toByte(), 0xC4.toByte(), 0xC5.toByte(),
            0xC6.toByte(), 0xC7.toByte(), 0xC8.toByte(), 0xC9.toByte(), 0xCA.toByte(), 0xD2.toByte(), 0xD3.toByte(), 0xD4.toByte(), 0xD5.toByte(), 0xD6.toByte(), 0xD7.toByte(), 0xD8.toByte(), 0xD9.toByte(), 0xDA.toByte(), 0xE1.toByte(), 0xE2.toByte(),
            0xE3.toByte(), 0xE4.toByte(), 0xE5.toByte(), 0xE6.toByte(), 0xE7.toByte(), 0xE8.toByte(), 0xE9.toByte(), 0xEA.toByte(), 0xF1.toByte(), 0xF2.toByte(), 0xF3.toByte(), 0xF4.toByte(), 0xF5.toByte(), 0xF6.toByte(), 0xF7.toByte(), 0xF8.toByte(),
            0xF9.toByte(), 0xFA.toByte(),
            0x11, 0x00, 0x02, 0x01, 0x02, 0x04, 0x04, 0x03, 0x04, 0x07, 0x05, 0x04, 0x04, 0x00, 0x01, 0x02, 0x77,
            0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
            0x13, 0x22, 0x32, 0x81.toByte(), 0x08, 0x14, 0x42, 0x91.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0xC1.toByte(), 0x09, 0x23, 0x33, 0x52, 0xF0.toByte(),
            0x15, 0x62, 0x72, 0xD1.toByte(), 0x0A, 0x16, 0x24, 0x34, 0xE1.toByte(), 0x25, 0xF1.toByte(), 0x17, 0x18, 0x19, 0x1A, 0x26,
            0x27, 0x28, 0x29, 0x2A, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
            0x49, 0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
            0x69, 0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x82.toByte(), 0x83.toByte(), 0x84.toByte(), 0x85.toByte(), 0x86.toByte(), 0x87.toByte(),
            0x88.toByte(), 0x89.toByte(), 0x8A.toByte(), 0x92.toByte(), 0x93.toByte(), 0x94.toByte(), 0x95.toByte(), 0x96.toByte(), 0x97.toByte(), 0x98.toByte(), 0x99.toByte(), 0x9A.toByte(), 0xA2.toByte(), 0xA3.toByte(), 0xA4.toByte(), 0xA5.toByte(),
            0xA6.toByte(), 0xA7.toByte(), 0xA8.toByte(), 0xA9.toByte(), 0xAA.toByte(), 0xB2.toByte(), 0xB3.toByte(), 0xB4.toByte(), 0xB5.toByte(), 0xB6.toByte(), 0xB7.toByte(), 0xB8.toByte(), 0xB9.toByte(), 0xBA.toByte(), 0xC2.toByte(), 0xC3.toByte(),
            0xC4.toByte(), 0xC5.toByte(), 0xC6.toByte(), 0xC7.toByte(), 0xC8.toByte(), 0xC9.toByte(), 0xCA.toByte(), 0xD2.toByte(), 0xD3.toByte(), 0xD4.toByte(), 0xD5.toByte(), 0xD6.toByte(), 0xD7.toByte(), 0xD8.toByte(), 0xD9.toByte(), 0xDA.toByte(),
            0xE2.toByte(), 0xE3.toByte(), 0xE4.toByte(), 0xE5.toByte(), 0xE6.toByte(), 0xE7.toByte(), 0xE8.toByte(), 0xE9.toByte(), 0xEA.toByte(), 0xF2.toByte(), 0xF3.toByte(), 0xF4.toByte(), 0xF5.toByte(), 0xF6.toByte(), 0xF7.toByte(), 0xF8.toByte(),
            0xF9.toByte(), 0xFA.toByte()
        )
    }
}
