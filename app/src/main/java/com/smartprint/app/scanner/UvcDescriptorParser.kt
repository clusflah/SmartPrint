package com.smartprint.app.scanner

/**
 * Pure-Kotlin USB Video Class (UVC 1.0 / 1.1 / 1.5) configuration descriptor parser.
 * Extracts MJPEG format/frame resolutions and Isochronous/Bulk streaming endpoints from
 * `UsbDeviceConnection.rawDescriptors`.
 */
object UvcDescriptorParser {

    private const val DESC_INTERFACE = 0x04
    private const val DESC_ENDPOINT = 0x05
    private const val DESC_CS_INTERFACE = 0x24

    private const val USB_CLASS_VIDEO = 0x0E
    private const val SUBCLASS_VIDEOCONTROL = 0x01
    private const val SUBCLASS_VIDEOSTREAMING = 0x02

    private const val VC_HEADER = 0x01
    private const val VS_FORMAT_MJPEG = 0x06
    private const val VS_FRAME_MJPEG = 0x07

    data class UvcFrameOption(
        val formatIndex: Int,
        val frameIndex: Int,
        val width: Int,
        val height: Int,
        val defaultFrameInterval: Int // in 100ns units (e.g. 333333 = 30fps)
    ) {
        val label: String get() = "${width}×${height}"
        val pixels: Long get() = width.toLong() * height.toLong()
    }

    data class UvcStreamingAlt(
        val interfaceNumber: Int,
        val altSetting: Int,
        val endpointAddress: Int,
        val maxPacketSize: Int, // Effective bytes per microframe (including HS multiplier)
        val isBulk: Boolean
    )

    data class UvcConfig(
        val controlInterfaceNumber: Int,
        val streamingInterfaceNumber: Int,
        val mjpegFrames: List<UvcFrameOption>,
        val streamingAlts: List<UvcStreamingAlt>,
        val bcdUvc: Int = 0x0110
    ) {
        fun pickBestDocumentFrame(): UvcFrameOption? {
            if (mjpegFrames.isEmpty()) return null
            // Prefer 1080p (1920x1080) first for optimal balance of text clarity and USB OTG stability
            val fhd = mjpegFrames
                .filter { it.width in 1280..1920 && it.height in 720..1080 }
                .maxByOrNull { it.pixels }
            if (fhd != null) return fhd

            val ideal = mjpegFrames
                .filter { it.width in 1280..2592 && it.height in 720..2048 }
                .maxByOrNull { it.pixels }
            return ideal ?: mjpegFrames.maxByOrNull { it.pixels }
        }

        /**
         * Picks the best full-sensor 4:3 resolution (avoids 16:9 sensor horizontal/vertical FOV cropping
         * that clips A4 left/right margins), falling back to pickBestDocumentFrame() if none available.
         */
        fun pickBestFullFovDocumentFrame(): UvcFrameOption? {
            if (mjpegFrames.isEmpty()) return null
            val fourByThree = mjpegFrames.filter { frame ->
                val ratio = frame.width.toFloat() / frame.height.toFloat()
                ratio in 1.25f..1.42f
            }
            val balanced43 = fourByThree
                .filter { it.width in 1600..2592 }
                .maxByOrNull { it.pixels }
            if (balanced43 != null) return balanced43
            val any43 = fourByThree.maxByOrNull { it.pixels }
            return any43 ?: pickBestDocumentFrame()
        }

        fun pickAltForPayload(maxPayloadTransferSize: Int): UvcStreamingAlt? {
            // If camera uses Bulk streaming (e.g., some CZUR / Eloam models), pick Bulk directly
            streamingAlts.firstOrNull { it.isBulk }?.let { return it }
            val isos = streamingAlts.filter { !it.isBulk && it.maxPacketSize > 0 }
                .sortedBy { it.maxPacketSize }
            if (isos.isEmpty()) return null
            if (maxPayloadTransferSize <= 0) {
                return isos.lastOrNull { it.maxPacketSize <= 2048 } ?: isos[isos.size / 2]
            }
            return isos.firstOrNull { it.maxPacketSize >= maxPayloadTransferSize } ?: isos.last()
        }
    }

    fun parse(rawDescriptors: ByteArray?): UvcConfig? {
        if (rawDescriptors == null || rawDescriptors.size < 9) return null

        var controlIntf = -1
        var streamingIntf = -1
        var bcdUvc = 0x0110
        var currentIntfClass = -1
        var currentIntfSubClass = -1
        var currentIntfNum = -1
        var currentAltSetting = 0

        var activeMjpegFormatIdx = -1
        val mjpegFrames = mutableListOf<UvcFrameOption>()
        val streamingAlts = mutableListOf<UvcStreamingAlt>()

        var offset = 0
        while (offset + 2 <= rawDescriptors.size) {
            val length = rawDescriptors[offset].toInt() and 0xFF
            if (length < 2 || offset + length > rawDescriptors.size) break
            val descType = rawDescriptors[offset + 1].toInt() and 0xFF

            when (descType) {
                DESC_INTERFACE -> {
                    if (length >= 9) {
                        currentIntfNum = rawDescriptors[offset + 2].toInt() and 0xFF
                        currentAltSetting = rawDescriptors[offset + 3].toInt() and 0xFF
                        currentIntfClass = rawDescriptors[offset + 5].toInt() and 0xFF
                        currentIntfSubClass = rawDescriptors[offset + 6].toInt() and 0xFF

                        if (currentIntfClass == USB_CLASS_VIDEO) {
                            if (currentIntfSubClass == SUBCLASS_VIDEOCONTROL && controlIntf < 0) {
                                controlIntf = currentIntfNum
                            } else if (currentIntfSubClass == SUBCLASS_VIDEOSTREAMING && streamingIntf < 0) {
                                streamingIntf = currentIntfNum
                            }
                        }
                    }
                }

                DESC_CS_INTERFACE -> {
                    if (currentIntfClass == USB_CLASS_VIDEO &&
                        currentIntfSubClass == SUBCLASS_VIDEOCONTROL &&
                        currentIntfNum == controlIntf &&
                        length >= 5
                    ) {
                        val subType = rawDescriptors[offset + 2].toInt() and 0xFF
                        if (subType == VC_HEADER) {
                            val parsedBcd = le16(rawDescriptors, offset + 3)
                            if (parsedBcd > 0) bcdUvc = parsedBcd
                        }
                    } else if (currentIntfClass == USB_CLASS_VIDEO &&
                        currentIntfSubClass == SUBCLASS_VIDEOSTREAMING &&
                        currentIntfNum == streamingIntf &&
                        length >= 4
                    ) {
                        val subType = rawDescriptors[offset + 2].toInt() and 0xFF
                        when (subType) {
                            VS_FORMAT_MJPEG -> {
                                activeMjpegFormatIdx = rawDescriptors[offset + 3].toInt() and 0xFF
                            }
                            VS_FRAME_MJPEG -> {
                                if (activeMjpegFormatIdx > 0 && length >= 25) {
                                    val frameIdx = rawDescriptors[offset + 3].toInt() and 0xFF
                                    val w = le16(rawDescriptors, offset + 5)
                                    val h = le16(rawDescriptors, offset + 7)
                                    val defaultInterval = le32(rawDescriptors, offset + 21)
                                    if (w > 0 && h > 0) {
                                        mjpegFrames.add(
                                            UvcFrameOption(
                                                formatIndex = activeMjpegFormatIdx,
                                                frameIndex = frameIdx,
                                                width = w,
                                                height = h,
                                                defaultFrameInterval = if (defaultInterval > 0) defaultInterval else 333333
                                            )
                                        )
                                    }
                                }
                            }
                            else -> {
                                // Leaving MJPEG format if another VS_FORMAT_* starts
                                if (subType == 0x04 || subType == 0x0A || subType == 0x0C ||
                                    subType == 0x10 || subType == 0x13 || subType == 0x16
                                ) {
                                    activeMjpegFormatIdx = -1
                                }
                            }
                        }
                    }
                }

                DESC_ENDPOINT -> {
                    if (currentIntfClass == USB_CLASS_VIDEO &&
                        currentIntfSubClass == SUBCLASS_VIDEOSTREAMING &&
                        currentIntfNum == streamingIntf &&
                        length >= 7
                    ) {
                        val epAddr = rawDescriptors[offset + 2].toInt() and 0xFF
                        val bmAttr = rawDescriptors[offset + 3].toInt() and 0x03
                        val isIn = (epAddr and 0x80) != 0
                        val isIso = bmAttr == 0x01
                        val isBulk = bmAttr == 0x02
                        if (isIn && (isIso || isBulk)) {
                            val rawMaxPkt = le16(rawDescriptors, offset + 4)
                            val baseSize = rawMaxPkt and 0x07FF
                            val multiplier = if (isIso) ((rawMaxPkt ushr 11) and 0x03) + 1 else 1
                            val effectiveMaxPkt = baseSize * multiplier
                            streamingAlts.add(
                                UvcStreamingAlt(
                                    interfaceNumber = currentIntfNum,
                                    altSetting = currentAltSetting,
                                    endpointAddress = epAddr,
                                    maxPacketSize = effectiveMaxPkt,
                                    isBulk = isBulk
                                )
                            )
                        }
                    }
                }
            }

            offset += length
        }

        if (streamingIntf < 0 || streamingAlts.isEmpty()) return null
        return UvcConfig(
            controlInterfaceNumber = if (controlIntf >= 0) controlIntf else 0,
            streamingInterfaceNumber = streamingIntf,
            mjpegFrames = mjpegFrames.distinctBy { it.width to it.height }.sortedByDescending { it.pixels },
            streamingAlts = streamingAlts,
            bcdUvc = bcdUvc
        )
    }

    private fun le16(buf: ByteArray, off: Int): Int {
        return (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)
    }

    private fun le32(buf: ByteArray, off: Int): Int {
        return (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)
    }
}
