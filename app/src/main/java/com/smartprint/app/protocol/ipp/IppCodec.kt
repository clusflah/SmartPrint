package com.smartprint.app.protocol.ipp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets

/**
 * RFC 8010 / RFC 8011 compliant IPP (Internet Printing Protocol) binary encoder & decoder.
 * Supports IPP 1.1 and IPP 2.0 (Get-Printer-Attributes, Print-Job, Validate-Job, Get-Job-Attributes, Cancel-Job).
 */
object IppCodec {

    // Operation IDs
    const val OP_PRINT_JOB = 0x0002
    const val OP_VALIDATE_JOB = 0x0004
    const val OP_CANCEL_JOB = 0x0008
    const val OP_GET_JOB_ATTRIBUTES = 0x0009
    const val OP_GET_PRINTER_ATTRIBUTES = 0x000B

    // Delimiter Tags
    const val TAG_OPERATION_ATTRIBUTES = 0x01
    const val TAG_JOB_ATTRIBUTES = 0x02
    const val TAG_END_OF_ATTRIBUTES = 0x03
    const val TAG_PRINTER_ATTRIBUTES = 0x04
    const val TAG_UNSUPPORTED_ATTRIBUTES = 0x05

    // Value Tags
    const val TAG_UNSUPPORTED = 0x10
    const val TAG_UNKNOWN = 0x12
    const val TAG_NO_VALUE = 0x13
    const val TAG_INTEGER = 0x21
    const val TAG_BOOLEAN = 0x22
    const val TAG_ENUM = 0x23
    const val TAG_OCTET_STRING = 0x30
    const val TAG_DATETIME = 0x31
    const val TAG_RESOLUTION = 0x32
    const val TAG_RANGE_OF_INTEGER = 0x33
    const val TAG_BEG_COLLECTION = 0x34
    const val TAG_TEXT_WITH_LANGUAGE = 0x35
    const val TAG_NAME_WITH_LANGUAGE = 0x36
    const val TAG_END_COLLECTION = 0x37
    const val TAG_TEXT_WITHOUT_LANGUAGE = 0x41
    const val TAG_NAME_WITHOUT_LANGUAGE = 0x42
    const val TAG_KEYWORD = 0x44
    const val TAG_URI = 0x45
    const val TAG_URI_SCHEME = 0x46
    const val TAG_CHARSET = 0x47
    const val TAG_NATURAL_LANGUAGE = 0x48
    const val TAG_MIME_MEDIA_TYPE = 0x49
    const val TAG_MEMBER_ATTR_NAME = 0x4A

    data class IppAttribute(
        val tag: Int,
        val name: String,
        val values: List<IppValue>
    )

    sealed class IppValue {
        data class IntVal(val value: Int) : IppValue()
        data class BoolVal(val value: Boolean) : IppValue()
        data class StringVal(val value: String) : IppValue()
        data class ResolutionVal(val crossFeedDpi: Int, val feedDpi: Int, val units: Int) : IppValue() {
            val dpi: Int get() = if (units == 4) (crossFeedDpi * 2.54).toInt() else crossFeedDpi
        }
        data class RangeVal(val lower: Int, val upper: Int) : IppValue()
        data class BytesVal(val value: ByteArray) : IppValue()
    }

    data class IppAttributeGroup(
        val groupTag: Int,
        val attributes: List<IppAttribute>
    )

    data class IppPacket(
        val versionMajor: Int = 2,
        val versionMinor: Int = 0,
        val operationOrStatus: Int,
        val requestId: Int,
        val groups: List<IppAttributeGroup>
    ) {
        val isSuccess: Boolean get() = operationOrStatus in 0x0000..0x00FF

        fun findStrings(attrName: String): List<String> =
            groups.flatMap { it.attributes }
                .filter { it.name == attrName }
                .flatMap { it.values }
                .mapNotNull {
                    when (it) {
                        is IppValue.StringVal -> it.value
                        else -> null
                    }
                }

        fun findFirstString(attrName: String): String? = findStrings(attrName).firstOrNull()

        fun findInts(attrName: String): List<Int> =
            groups.flatMap { it.attributes }
                .filter { it.name == attrName }
                .flatMap { it.values }
                .mapNotNull { (it as? IppValue.IntVal)?.value }

        fun findFirstInt(attrName: String): Int? = findInts(attrName).firstOrNull()

        fun findFirstBool(attrName: String): Boolean? =
            groups.flatMap { it.attributes }
                .filter { it.name == attrName }
                .flatMap { it.values }
                .mapNotNull { (it as? IppValue.BoolVal)?.value }
                .firstOrNull()

        fun findResolutions(attrName: String): List<IppValue.ResolutionVal> =
            groups.flatMap { it.attributes }
                .filter { it.name == attrName }
                .flatMap { it.values }
                .mapNotNull { it as? IppValue.ResolutionVal }

        val statusMessage: String
            get() = findFirstString("status-message")
                ?: statusCodeName(operationOrStatus)
    }

    fun statusCodeName(code: Int): String = when (code) {
        0x0000 -> "successful-ok"
        0x0001 -> "successful-ok-ignored-or-substituted-attributes"
        0x0002 -> "successful-ok-conflicting-attributes"
        0x0400 -> "client-error-bad-request"
        0x0401 -> "client-error-forbidden"
        0x0402 -> "client-error-not-authenticated"
        0x0403 -> "client-error-not-authorized"
        0x0404 -> "client-error-not-possible"
        0x0406 -> "client-error-not-found"
        0x040A -> "client-error-document-format-not-supported"
        0x040B -> "client-error-attributes-or-values-not-supported"
        0x0500 -> "server-error-internal-error"
        0x0503 -> "server-error-version-not-supported"
        0x0507 -> "server-error-busy"
        else -> "ipp-status-0x${code.toString(16).padStart(4, '0')}"
    }

    fun encode(packet: IppPacket): ByteArray {
        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)

        out.writeByte(packet.versionMajor)
        out.writeByte(packet.versionMinor)
        out.writeShort(packet.operationOrStatus)
        out.writeInt(packet.requestId)

        for (group in packet.groups) {
            out.writeByte(group.groupTag)
            for (attr in group.attributes) {
                attr.values.forEachIndexed { index, value ->
                    out.writeByte(attr.tag)
                    if (index == 0) {
                        val nameBytes = attr.name.toByteArray(StandardCharsets.UTF_8)
                        out.writeShort(nameBytes.size)
                        out.write(nameBytes)
                    } else {
                        // Additional value for multi-valued attribute: name length = 0
                        out.writeShort(0)
                    }
                    writeValue(out, attr.tag, value)
                }
            }
        }

        out.writeByte(TAG_END_OF_ATTRIBUTES)
        out.flush()
        return baos.toByteArray()
    }

    private fun writeValue(out: DataOutputStream, tag: Int, value: IppValue) {
        when (value) {
            is IppValue.IntVal -> {
                out.writeShort(4)
                out.writeInt(value.value)
            }
            is IppValue.BoolVal -> {
                out.writeShort(1)
                out.writeByte(if (value.value) 1 else 0)
            }
            is IppValue.StringVal -> {
                val bytes = value.value.toByteArray(StandardCharsets.UTF_8)
                out.writeShort(bytes.size)
                out.write(bytes)
            }
            is IppValue.ResolutionVal -> {
                out.writeShort(9)
                out.writeInt(value.crossFeedDpi)
                out.writeInt(value.feedDpi)
                out.writeByte(value.units)
            }
            is IppValue.RangeVal -> {
                out.writeShort(8)
                out.writeInt(value.lower)
                out.writeInt(value.upper)
            }
            is IppValue.BytesVal -> {
                out.writeShort(value.value.size)
                out.write(value.value)
            }
        }
    }

    fun decode(bytes: ByteArray): IppPacket {
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val versionMajor = dis.readUnsignedByte()
        val versionMinor = dis.readUnsignedByte()
        val statusCode = dis.readUnsignedShort()
        val requestId = dis.readInt()

        val groups = mutableListOf<IppAttributeGroup>()
        var currentGroupTag: Int? = null
        var currentAttrs = mutableListOf<IppAttribute>()

        var lastAttrName: String? = null
        var lastAttrTag: Int = TAG_KEYWORD
        val lastValues = mutableListOf<IppValue>()

        fun flushLastAttr() {
            val name = lastAttrName
            if (name != null) {
                currentAttrs.add(IppAttribute(lastAttrTag, name, lastValues.toList()))
                lastAttrName = null
                lastValues.clear()
            }
        }

        fun flushGroup() {
            flushLastAttr()
            val gTag = currentGroupTag
            if (gTag != null) {
                groups.add(IppAttributeGroup(gTag, currentAttrs.toList()))
                currentAttrs = mutableListOf()
            }
        }

        while (dis.available() > 0) {
            val tag = dis.readUnsignedByte()
            if (tag == TAG_END_OF_ATTRIBUTES) {
                flushGroup()
                break
            }
            if (tag in 0x00..0x0F) {
                flushGroup()
                currentGroupTag = tag
                continue
            }

            if (dis.available() < 2) break
            val nameLen = dis.readUnsignedShort()
            val nameBytes = ByteArray(nameLen)
            dis.readFully(nameBytes)
            val name = String(nameBytes, StandardCharsets.UTF_8)

            if (dis.available() < 2) break
            val valueLen = dis.readUnsignedShort()
            val valueBytes = ByteArray(valueLen)
            dis.readFully(valueBytes)

            val parsedValue = parseValue(tag, valueBytes)

            if (nameLen > 0) {
                flushLastAttr()
                lastAttrName = name
                lastAttrTag = tag
                if (parsedValue != null) {
                    lastValues.add(parsedValue)
                }
            } else {
                // Multi-value continuation or collection member
                if (tag != TAG_END_COLLECTION && parsedValue != null) {
                    lastValues.add(parsedValue)
                }
            }
        }

        return IppPacket(
            versionMajor = versionMajor,
            versionMinor = versionMinor,
            operationOrStatus = statusCode,
            requestId = requestId,
            groups = groups
        )
    }

    private fun parseValue(tag: Int, data: ByteArray): IppValue? {
        return when (tag) {
            TAG_INTEGER, TAG_ENUM -> {
                if (data.size >= 4) {
                    val v = ((data[0].toInt() and 0xFF) shl 24) or
                        ((data[1].toInt() and 0xFF) shl 16) or
                        ((data[2].toInt() and 0xFF) shl 8) or
                        (data[3].toInt() and 0xFF)
                    IppValue.IntVal(v)
                } else null
            }
            TAG_BOOLEAN -> {
                if (data.isNotEmpty()) IppValue.BoolVal(data[0].toInt() != 0) else null
            }
            TAG_RESOLUTION -> {
                if (data.size >= 9) {
                    val x = ((data[0].toInt() and 0xFF) shl 24) or
                        ((data[1].toInt() and 0xFF) shl 16) or
                        ((data[2].toInt() and 0xFF) shl 8) or
                        (data[3].toInt() and 0xFF)
                    val y = ((data[4].toInt() and 0xFF) shl 24) or
                        ((data[5].toInt() and 0xFF) shl 16) or
                        ((data[6].toInt() and 0xFF) shl 8) or
                        (data[7].toInt() and 0xFF)
                    val units = data[8].toInt() and 0xFF
                    IppValue.ResolutionVal(x, y, units)
                } else null
            }
            TAG_RANGE_OF_INTEGER -> {
                if (data.size >= 8) {
                    val lo = ((data[0].toInt() and 0xFF) shl 24) or
                        ((data[1].toInt() and 0xFF) shl 16) or
                        ((data[2].toInt() and 0xFF) shl 8) or
                        (data[3].toInt() and 0xFF)
                    val hi = ((data[4].toInt() and 0xFF) shl 24) or
                        ((data[5].toInt() and 0xFF) shl 16) or
                        ((data[6].toInt() and 0xFF) shl 8) or
                        (data[7].toInt() and 0xFF)
                    IppValue.RangeVal(lo, hi)
                } else null
            }
            TAG_TEXT_WITH_LANGUAGE, TAG_NAME_WITH_LANGUAGE -> {
                // 2-byte lang len + lang + 2-byte text len + text
                if (data.size >= 4) {
                    val langLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                    val textLenOffset = 2 + langLen
                    if (textLenOffset + 2 <= data.size) {
                        val textLen = ((data[textLenOffset].toInt() and 0xFF) shl 8) or
                            (data[textLenOffset + 1].toInt() and 0xFF)
                        val start = textLenOffset + 2
                        val end = (start + textLen).coerceAtMost(data.size)
                        IppValue.StringVal(String(data, start, end - start, StandardCharsets.UTF_8))
                    } else IppValue.StringVal(String(data, StandardCharsets.UTF_8))
                } else IppValue.StringVal(String(data, StandardCharsets.UTF_8))
            }
            TAG_TEXT_WITHOUT_LANGUAGE,
            TAG_NAME_WITHOUT_LANGUAGE,
            TAG_KEYWORD,
            TAG_URI,
            TAG_URI_SCHEME,
            TAG_CHARSET,
            TAG_NATURAL_LANGUAGE,
            TAG_MIME_MEDIA_TYPE,
            TAG_MEMBER_ATTR_NAME -> IppValue.StringVal(String(data, StandardCharsets.UTF_8))
            TAG_UNSUPPORTED, TAG_UNKNOWN, TAG_NO_VALUE, TAG_BEG_COLLECTION, TAG_END_COLLECTION -> null
            else -> IppValue.BytesVal(data)
        }
    }

    // Helper builders
    fun strAttr(tag: Int, name: String, vararg values: String) =
        IppAttribute(tag, name, values.map { IppValue.StringVal(it) })

    fun intAttr(tag: Int, name: String, value: Int) =
        IppAttribute(tag, name, listOf(IppValue.IntVal(value)))

    fun buildGetPrinterAttributesRequest(
        printerUri: String,
        requestId: Int = 1,
        majorVersion: Int = 2,
        minorVersion: Int = 0
    ): ByteArray {
        val opAttrs = listOf(
            strAttr(TAG_CHARSET, "attributes-charset", "utf-8"),
            strAttr(TAG_NATURAL_LANGUAGE, "attributes-natural-language", "zh-cn"),
            strAttr(TAG_URI, "printer-uri", printerUri),
            strAttr(TAG_NAME_WITHOUT_LANGUAGE, "requesting-user-name", "SmartPrint"),
            strAttr(
                TAG_KEYWORD,
                "requested-attributes",
                "printer-name",
                "printer-make-and-model",
                "printer-info",
                "printer-location",
                "printer-state",
                "printer-state-reasons",
                "printer-device-id",
                "document-format-supported",
                "document-format-default",
                "media-supported",
                "media-default",
                "sides-supported",
                "print-color-mode-supported",
                "color-supported",
                "printer-resolution-supported",
                "printer-resolution-default",
                "pwg-raster-document-resolution-supported",
                "pclm-source-resolution-supported",
                "urf-supported",
                "marker-names",
                "marker-colors",
                "marker-levels"
            )
        )
        return encode(
            IppPacket(
                versionMajor = majorVersion,
                versionMinor = minorVersion,
                operationOrStatus = OP_GET_PRINTER_ATTRIBUTES,
                requestId = requestId,
                groups = listOf(IppAttributeGroup(TAG_OPERATION_ATTRIBUTES, opAttrs))
            )
        )
    }

    fun buildPrintJobHeader(
        printerUri: String,
        jobName: String,
        documentFormat: String,
        copies: Int,
        media: String,
        colorMode: String,
        sides: String,
        printQuality: Int,
        orientationEnum: Int?,
        requestId: Int = 2,
        majorVersion: Int = 2,
        minorVersion: Int = 0
    ): ByteArray {
        val opAttrs = listOf(
            strAttr(TAG_CHARSET, "attributes-charset", "utf-8"),
            strAttr(TAG_NATURAL_LANGUAGE, "attributes-natural-language", "zh-cn"),
            strAttr(TAG_URI, "printer-uri", printerUri),
            strAttr(TAG_NAME_WITHOUT_LANGUAGE, "requesting-user-name", "SmartPrint"),
            strAttr(TAG_NAME_WITHOUT_LANGUAGE, "job-name", jobName.take(120)),
            strAttr(TAG_MIME_MEDIA_TYPE, "document-format", documentFormat)
        )

        val jobAttrs = mutableListOf(
            intAttr(TAG_INTEGER, "copies", copies.coerceIn(1, 99)),
            strAttr(TAG_KEYWORD, "media", media),
            strAttr(TAG_KEYWORD, "print-color-mode", colorMode),
            strAttr(TAG_KEYWORD, "sides", sides),
            intAttr(TAG_ENUM, "print-quality", printQuality)
        )
        if (orientationEnum != null) {
            jobAttrs.add(intAttr(TAG_ENUM, "orientation-requested", orientationEnum))
        }

        return encode(
            IppPacket(
                versionMajor = majorVersion,
                versionMinor = minorVersion,
                operationOrStatus = OP_PRINT_JOB,
                requestId = requestId,
                groups = listOf(
                    IppAttributeGroup(TAG_OPERATION_ATTRIBUTES, opAttrs),
                    IppAttributeGroup(TAG_JOB_ATTRIBUTES, jobAttrs)
                )
            )
        )
    }

    fun buildCancelJobRequest(
        printerUri: String,
        jobId: Int,
        requestId: Int = 3
    ): ByteArray {
        val opAttrs = listOf(
            strAttr(TAG_CHARSET, "attributes-charset", "utf-8"),
            strAttr(TAG_NATURAL_LANGUAGE, "attributes-natural-language", "zh-cn"),
            strAttr(TAG_URI, "printer-uri", printerUri),
            intAttr(TAG_INTEGER, "job-id", jobId),
            strAttr(TAG_NAME_WITHOUT_LANGUAGE, "requesting-user-name", "SmartPrint")
        )
        return encode(
            IppPacket(
                versionMajor = 2,
                versionMinor = 0,
                operationOrStatus = OP_CANCEL_JOB,
                requestId = requestId,
                groups = listOf(IppAttributeGroup(TAG_OPERATION_ATTRIBUTES, opAttrs))
            )
        )
    }
}
