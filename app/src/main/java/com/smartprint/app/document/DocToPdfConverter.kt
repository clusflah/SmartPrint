package com.smartprint.app.document

import android.text.Layout
import com.smartprint.app.document.DocxToPdfConverter.DocxBlock
import com.smartprint.app.document.DocxToPdfConverter.InlineElement
import com.smartprint.app.document.DocxToPdfConverter.ParsedDocx
import com.smartprint.app.document.DocxToPdfConverter.TableCell
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Inflater
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Pure-Kotlin converter for legacy Word (.doc) and Word-compatible (.rtf / Word 2003 XML / MHTML / HTML)
 * documents into structured [DocxToPdfConverter.ParsedDocx] blocks and paginated A4 PDFs.
 *
 * Real-world `.doc` files shared via QQ, WeChat, WPS, and school homework systems come in several formats:
 * 1. True Microsoft Word 97–2003 Binary (OLE2 / [MS-CFB] + [MS-DOC] + [MS-ODRAW]), including >6.8 MB files
 *    with external DIFAT chains, Chinese UTF-16LE / ANSI piece tables, CHPX/PAPX formatting, tables,
 *    textboxes, inline pictures (PICF + Data stream), floating shapes (PlcSpaMom + DggInfo/BStore),
 *    DIB-to-BMP synthesis, and WMF/EMF embedded bitmap extraction.
 * 2. OOXML `.docx` renamed with `.doc` extension (ZIP magic `PK\x03\x04`).
 * 3. RTF (`{\rtf...`) saved as `.doc` (including GBK/GB18030 hex escapes, `\uN` Unicode, tables, `\pict` images).
 * 4. Word 2003 XML (`<w:wordDocument>`) saved as `.doc` (including `<w:binData>` base64 images).
 * 5. MHTML (`multipart/related`) or HTML saved as `.doc` (common from Chinese question banks / WPS exports).
 */
object DocToPdfConverter {

    enum class DetectedDocFormat {
        OLE2_WORD97,
        DOCX_ZIP,
        RTF,
        WORD2003_XML,
        MHTML,
        HTML,
        PDF,
        PLAIN_TEXT
    }

    private const val COLOR_BLACK = 0xFF000000.toInt()

    // Windows-1252 mapping for bytes 0x80..0x9F (used by MS-DOC compressed ANSI pieces)
    private val CP1252_HIGH = charArrayOf(
        '\u20AC', '\u0081', '\u201A', '\u0192', '\u201E', '\u2026', '\u2020', '\u2021',
        '\u02C6', '\u2030', '\u0160', '\u2039', '\u0152', '\u008D', '\u017D', '\u008F',
        '\u0090', '\u2018', '\u2019', '\u201C', '\u201D', '\u2022', '\u2013', '\u2014',
        '\u02DC', '\u2122', '\u0161', '\u203A', '\u0153', '\u009D', '\u017E', '\u0178'
    )

    // Classic Word 16-color palette for sprmCIco (0x2A42)
    private val WORD_ICO_COLORS = intArrayOf(
        COLOR_BLACK,          // 0: Auto
        COLOR_BLACK,          // 1: Black
        0xFF0000FF.toInt(),   // 2: Blue
        0xFF00FFFF.toInt(),   // 3: Cyan
        0xFF008000.toInt(),   // 4: Green
        0xFFFF00FF.toInt(),   // 5: Magenta
        0xFFFF0000.toInt(),   // 6: Red
        0xFFEAB308.toInt(),   // 7: Yellow (slightly darkened for white paper legibility)
        COLOR_BLACK,          // 8: White -> fallback to black on white paper
        0xFF000080.toInt(),   // 9: Dark Blue
        0xFF008080.toInt(),   // 10: Dark Cyan
        0xFF006400.toInt(),   // 11: Dark Green
        0xFF800080.toInt(),   // 12: Dark Magenta
        0xFF800000.toInt(),   // 13: Dark Red
        0xFF808000.toInt(),   // 14: Dark Yellow
        0xFF64748B.toInt(),   // 15: Dark Gray
        0xFF94A3B8.toInt()    // 16: Light Gray
    )

    fun detectFormat(bytes: ByteArray): DetectedDocFormat {
        if (bytes.isEmpty()) return DetectedDocFormat.PLAIN_TEXT
        if (Ole2CompoundFile.isOle2(bytes)) return DetectedDocFormat.OLE2_WORD97
        if (bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
        ) {
            return DetectedDocFormat.DOCX_ZIP
        }
        if (bytes.size >= 5 &&
            bytes[0] == 0x25.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x44.toByte() && bytes[3] == 0x46.toByte() && bytes[4] == 0x2D.toByte()
        ) {
            return DetectedDocFormat.PDF
        }

        // Skip optional UTF-8 BOM and leading ASCII whitespace for text-based container sniffing
        var start = 0
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) {
            start = 3
        }
        while (start < bytes.size && start < 256 &&
            (bytes[start] == ' '.code.toByte() || bytes[start] == '\t'.code.toByte() ||
                bytes[start] == '\r'.code.toByte() || bytes[start] == '\n'.code.toByte())
        ) {
            start++
        }
        val probeLen = (bytes.size - start).coerceAtMost(2048)
        if (probeLen <= 0) return DetectedDocFormat.PLAIN_TEXT
        val head = String(bytes, start, probeLen, StandardCharsets.ISO_8859_1)
        val headLower = head.lowercase()

        if (headLower.startsWith("{\\rtf")) {
            return DetectedDocFormat.RTF
        }
        if ((headLower.startsWith("<?xml") || headLower.startsWith("<w:worddocument") || headLower.startsWith("<worddocument")) &&
            (headLower.contains("worddocument") ||
                headLower.contains("schemas.microsoft.com/office/word/2003/wordml") ||
                headLower.contains("progid=\"word.document\""))
        ) {
            return DetectedDocFormat.WORD2003_XML
        }
        if (headLower.contains("content-type: multipart/") ||
            (headLower.startsWith("mime-version:") && headLower.contains("multipart/")) ||
            (headLower.startsWith("from:") && headLower.contains("mime-version:"))
        ) {
            return DetectedDocFormat.MHTML
        }
        if (headLower.startsWith("<!doctype html") ||
            headLower.startsWith("<html") ||
            headLower.contains("<html") ||
            headLower.contains("<body") ||
            (headLower.contains("<meta") && (headLower.contains("<p") || headLower.contains("<div") || headLower.contains("<table")))
        ) {
            return DetectedDocFormat.HTML
        }
        return DetectedDocFormat.PLAIN_TEXT
    }

    fun parseDoc(input: InputStream): ParsedDocx {
        return parseDoc(input.readBytes())
    }

    fun parseDoc(bytes: ByteArray): ParsedDocx {
        if (bytes.isEmpty()) throw IOException("Word (.doc) 文件为空")
        return when (detectFormat(bytes)) {
            DetectedDocFormat.OLE2_WORD97 -> parseOle2WordDoc(bytes)
            DetectedDocFormat.DOCX_ZIP -> DocxToPdfConverter.parseDocx(ByteArrayInputStream(bytes))
            DetectedDocFormat.RTF -> parseRtfDoc(bytes)
            DetectedDocFormat.WORD2003_XML -> parseWord2003Xml(bytes)
            DetectedDocFormat.MHTML -> parseMhtmlDoc(bytes)
            DetectedDocFormat.HTML -> parseHtmlDoc(bytes, emptyMap())
            DetectedDocFormat.PDF -> throw IOException("该文件实际为 PDF 格式")
            DetectedDocFormat.PLAIN_TEXT -> parsePlainTextDoc(bytes)
        }
    }

    fun convertToPdf(input: InputStream, outputPdfFile: File): Int {
        val bytes = input.readBytes()
        val parsed = parseDoc(bytes)
        return DocxToPdfConverter.renderParsedToPdf(parsed, outputPdfFile, formatLabel = "DOC")
    }

    // ============================================================================================
    // 1. True Word 97–2003 Binary (.doc) Parser ([MS-CFB] + [MS-DOC] + [MS-ODRAW])
    // ============================================================================================

    private data class Piece(
        val cpStart: Int,
        val cpEnd: Int,
        val byteOffset: Int,
        val isCompressed: Boolean
    ) {
        val stride: Int get() = if (isCompressed) 1 else 2
        val fcStart: Int get() = byteOffset
        val fcEnd: Int get() = byteOffset + (cpEnd - cpStart) * stride
    }

    private data class ChpProps(
        var bold: Boolean = false,
        var italic: Boolean = false,
        var underline: Boolean = false,
        var fontSizePt: Float = 10.5f,
        var color: Int = COLOR_BLACK,
        var fSpec: Boolean = false,
        var fData: Boolean = false,
        var fOle2: Boolean = false,
        var fcPic: Int = -1,
        var vanished: Boolean = false,
        var deleted: Boolean = false
    )

    private data class ChpInterval(
        val fcStart: Int,
        val fcEnd: Int,
        val props: ChpProps
    )

    private data class PapProps(
        var istd: Int = 0,
        var alignment: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL,
        var spaceBeforePt: Float = 0f,
        var spaceAfterPt: Float = 5f,
        var pageBreakBefore: Boolean = false,
        var fInTable: Boolean = false,
        var fTtp: Boolean = false,
        var tableDepth: Int = 0,
        var outlineLevel: Int = 9
    )

    private data class PapInterval(
        val fcStart: Int,
        val fcEnd: Int,
        val props: PapProps
    )

    private data class ExtractedImage(
        val name: String,
        val bytes: ByteArray,
        val widthPt: Float? = null,
        val heightPt: Float? = null
    )

    private fun parseOle2WordDoc(bytes: ByteArray): ParsedDocx {
        val ole = Ole2CompoundFile.parse(bytes)
        val wordDoc = ole.getTopLevelStream("WordDocument")
            ?: throw IOException("未找到 Word 正文流 (WordDocument)，该文件可能不是 Word 文档")

        if (wordDoc.size < 32) {
            throw IOException("Word (.doc) 文件头损坏")
        }

        val wIdent = Ole2CompoundFile.readUInt16LE(wordDoc, 0x00)
        val nFib = Ole2CompoundFile.readUInt16LE(wordDoc, 0x02)
        val flags = Ole2CompoundFile.readUInt16LE(wordDoc, 0x0A)
        val fEncrypted = (flags and 0x0100) != 0
        val fWhichTblStm = (flags and 0x0200) != 0

        if (fEncrypted) {
            throw IOException("该 Word (.doc) 文档已加密保护，请先解除密码保护后再打印")
        }

        // Legacy Word 6.0 / Word 95 fallback
        if (wIdent == 0xA5DC || (nFib in 1 until 0x00C1 && wIdent != 0xA5EC)) {
            return parseLegacyWord6Doc(wordDoc)
        }

        val tableStream = (if (fWhichTblStm) ole.getTopLevelStream("1Table") else ole.getTopLevelStream("0Table"))
            ?: ole.getTopLevelStream("1Table")
            ?: ole.getTopLevelStream("0Table")
            ?: ByteArray(0)
        val dataStream = ole.getTopLevelStream("Data") ?: ByteArray(0)

        // Parse variable-length FIB sections starting at 0x20
        val csw = Ole2CompoundFile.readUInt16LE(wordDoc, 0x20)
        val fibRgLwOffset = 0x22 + csw * 2
        if (fibRgLwOffset + 2 > wordDoc.size) {
            throw IOException("Word (.doc) FIB 结构不完整")
        }
        val cslw = Ole2CompoundFile.readUInt16LE(wordDoc, fibRgLwOffset)
        val fibRgLwStart = fibRgLwOffset + 2

        fun lw(index: Int): Int {
            if (index >= cslw) return 0
            val off = fibRgLwStart + index * 4
            if (off + 4 > wordDoc.size) return 0
            return Ole2CompoundFile.readInt32LE(wordDoc, off)
        }

        val ccpText = lw(3).coerceAtLeast(0)
        val ccpFtn = lw(4).coerceAtLeast(0)
        val ccpHdd = lw(5).coerceAtLeast(0)
        val ccpMcr = lw(6).coerceAtLeast(0)
        val ccpAtn = lw(7).coerceAtLeast(0)
        val ccpEdn = lw(8).coerceAtLeast(0)
        val ccpTxbx = lw(9).coerceAtLeast(0)

        val fibRgFcLcbOffset = fibRgLwStart + cslw * 4
        val cbRgFcLcb = if (fibRgFcLcbOffset + 2 <= wordDoc.size) {
            Ole2CompoundFile.readUInt16LE(wordDoc, fibRgFcLcbOffset)
        } else {
            0
        }
        val fibRgFcLcbStart = fibRgFcLcbOffset + 2

        fun fcLcb(pairIndex: Int): Pair<Int, Int> {
            if (pairIndex >= cbRgFcLcb) return 0 to 0
            val off = fibRgFcLcbStart + pairIndex * 8
            if (off + 8 > wordDoc.size) return 0 to 0
            val fc = Ole2CompoundFile.readInt32LE(wordDoc, off)
            val lcb = Ole2CompoundFile.readInt32LE(wordDoc, off + 4)
            return fc to lcb
        }

        val (fcPlcfBteChpx, lcbPlcfBteChpx) = fcLcb(12)
        val (fcPlcfBtePapx, lcbPlcfBtePapx) = fcLcb(13)
        val (fcClx, lcbClx) = fcLcb(33)
        val (fcPlcSpaMom, lcbPlcSpaMom) = fcLcb(40)
        val (fcDggInfo, lcbDggInfo) = fcLcb(50)

        // 1. Parse Piece Table (Clx -> PlcPcd)
        val pieces = if (tableStream.isNotEmpty() && lcbClx > 0) {
            parsePieceTable(tableStream, fcClx, lcbClx)
        } else {
            emptyList()
        }

        if (pieces.isEmpty()) {
            // Fallback for simple non-complex file without Clx
            return parseLegacyWord6Doc(wordDoc)
        }

        val totalPieceCps = pieces.last().cpEnd
        val mainDocEndCp = if (ccpText > 0) ccpText.coerceAtMost(totalPieceCps) else totalPieceCps

        // 2. Parse CHPX & PAPX FKP tables
        val chpIntervals = parseChpxFkps(wordDoc, tableStream, fcPlcfBteChpx, lcbPlcfBteChpx)
        val papIntervals = parsePapxFkps(wordDoc, tableStream, dataStream, fcPlcfBtePapx, lcbPlcfBtePapx)

        // 3. Parse OfficeArt Drawings (BStore + Main/Header shapes + PlcSpaMom CP->Image map)
        val officeArt = if (tableStream.isNotEmpty() && lcbDggInfo > 0) {
            parseOfficeArtContent(tableStream, fcDggInfo, lcbDggInfo, wordDoc)
        } else {
            OfficeArtResult(emptyList(), emptyMap(), emptySet())
        }
        val spaImagesByCp = if (tableStream.isNotEmpty() && lcbPlcSpaMom > 0 && officeArt.bstore.isNotEmpty()) {
            parsePlcSpaMom(tableStream, fcPlcSpaMom, lcbPlcSpaMom, officeArt)
        } else {
            emptyMap()
        }

        // 4. Reconstruct Main Document blocks (styled paragraphs, tables, inline & floating images)
        val blocks = mutableListOf<DocxBlock>()
        val placedImageHashes = HashSet<Long>()
        val placedBstorePibs = HashSet<Int>()

        fun registerPlacedImage(imgBytes: ByteArray) {
            placedImageHashes.add(imageFingerprint(imgBytes))
        }

        // Track which bstore pibs were matched via spaImagesByCp
        val cpToPib = spaImagesByCp.mapValues { it.value.first }

        extractStoryRange(
            wordDoc = wordDoc,
            dataStream = dataStream,
            pieces = pieces,
            chpIntervals = chpIntervals,
            papIntervals = papIntervals,
            bstore = officeArt.bstore,
            spaImagesByCp = spaImagesByCp.mapValues { it.value.second },
            cpStart = 0,
            cpEnd = mainDocEndCp,
            outBlocks = blocks,
            onImagePlaced = { cp, bytesPlaced ->
                registerPlacedImage(bytesPlaced)
                cpToPib[cp]?.let { placedBstorePibs.add(it) }
            }
        )

        // 5. Extract Main Document Textboxes (ccpTxbx > 0) — common in school worksheets/headers
        if (ccpTxbx > 1) {
            val txbxStart = ccpText + ccpFtn + ccpHdd + ccpMcr + ccpAtn + ccpEdn
            val txbxEnd = (txbxStart + ccpTxbx - 1).coerceAtMost(totalPieceCps)
            if (txbxStart in 0 until txbxEnd) {
                extractStoryRange(
                    wordDoc = wordDoc,
                    dataStream = dataStream,
                    pieces = pieces,
                    chpIntervals = chpIntervals,
                    papIntervals = papIntervals,
                    bstore = officeArt.bstore,
                    spaImagesByCp = emptyMap(),
                    cpStart = txbxStart,
                    cpEnd = txbxEnd,
                    outBlocks = blocks,
                    onImagePlaced = { _, bytesPlaced -> registerPlacedImage(bytesPlaced) }
                )
            }
        }

        // 6. Tier-3 Fallback: append any unplaced Main-Doc BStore images (not in headers)
        var mediaCount = countImagesInBlocks(blocks)
        if (officeArt.bstore.isNotEmpty()) {
            officeArt.bstore.forEachIndexed { idx, img ->
                val pib = idx + 1
                if (img != null &&
                    pib !in placedBstorePibs &&
                    pib !in officeArt.headerPibs &&
                    imageFingerprint(img.bytes) !in placedImageHashes
                ) {
                    placedImageHashes.add(imageFingerprint(img.bytes))
                    blocks.add(
                        DocxBlock.Paragraph(
                            alignment = Layout.Alignment.ALIGN_CENTER,
                            spaceAfterPt = 6f,
                            elements = listOf(InlineElement.ImageRun(img.name, img.bytes, img.widthPt, img.heightPt))
                        )
                    )
                    mediaCount++
                }
            }
        }

        // 7. Tier-3 Deep Recovery: if NO images were placed via PICF/BStore, scan Data & WordDocument
        // for embedded OfficeArt blips or raw JPEG/PNG images (handles non-standard WPS/tool .doc outputs)
        if (mediaCount == 0) {
            val recovered = mutableListOf<ExtractedImage>()
            if (dataStream.size >= 512) {
                scanRawImagesInStream(dataStream, "data", placedImageHashes, recovered)
            }
            if (recovered.isEmpty() && wordDoc.size >= 4096) {
                scanRawImagesInStream(wordDoc, "worddoc", placedImageHashes, recovered)
            }
            if (recovered.isEmpty()) {
                // Also inspect ObjectPool streams for embedded picture objects
                for ((path, streamBytes) in ole.getAllStreams()) {
                    if (path.startsWith("ObjectPool/", ignoreCase = true) && streamBytes.size >= 512) {
                        scanRawImagesInStream(streamBytes, path, placedImageHashes, recovered)
                    }
                }
            }
            // Filter out tiny thumbnails (< 2 KB) if we also found real high-res images
            val hasSubstantial = recovered.any { it.bytes.size >= 2048 }
            val filtered = if (hasSubstantial) recovered.filter { it.bytes.size >= 2048 } else recovered
            val textCharsNow = countTextCharsInBlocks(blocks)
            filtered.forEachIndexed { idx, img ->
                if (textCharsNow < 5 && idx > 0) blocks.add(DocxBlock.PageBreak)
                blocks.add(
                    DocxBlock.Paragraph(
                        alignment = Layout.Alignment.ALIGN_CENTER,
                        spaceAfterPt = if (textCharsNow < 5) 0f else 6f,
                        elements = listOf(InlineElement.ImageRun(img.name, img.bytes, img.widthPt, img.heightPt))
                    )
                )
                mediaCount++
            }
        }

        return ParsedDocx(
            blocks = blocks,
            mediaCount = mediaCount,
            extractedTextChars = countTextCharsInBlocks(blocks)
        )
    }

    private fun parseLegacyWord6Doc(wordDoc: ByteArray): ParsedDocx {
        val fcMin = Ole2CompoundFile.readInt32LE(wordDoc, 0x18).coerceIn(0, wordDoc.size)
        val fcMac = Ole2CompoundFile.readInt32LE(wordDoc, 0x1C).coerceIn(fcMin, wordDoc.size)
        if (fcMac <= fcMin) {
            throw IOException("无法从旧版 Word (.doc) 中提取正文内容")
        }
        val slice = wordDoc.copyOfRange(fcMin, fcMac)
        val text = decodeLikelyChineseOrAnsi(slice)
        return plainTextToParsedDocx(text)
    }

    private fun parsePieceTable(table: ByteArray, fcClx: Int, lcbClx: Int): List<Piece> {
        if (fcClx < 0 || lcbClx <= 0 || fcClx >= table.size) return emptyList()
        val end = (fcClx + lcbClx).coerceAtMost(table.size)
        var pos = fcClx

        // Skip zero or more Prc (0x01) records
        while (pos < end && table[pos] == 0x01.toByte()) {
            if (pos + 3 > end) return emptyList()
            val cbGrpprl = Ole2CompoundFile.readUInt16LE(table, pos + 1)
            pos += 3 + cbGrpprl
        }

        if (pos + 5 > end || table[pos] != 0x02.toByte()) return emptyList()
        val lcbPcdt = Ole2CompoundFile.readInt32LE(table, pos + 1)
        val plcStart = pos + 5
        val plcEnd = (plcStart + lcbPcdt).coerceAtMost(end)
        val avail = plcEnd - plcStart
        if (avail < 16) return emptyList()

        // PlcPcd has (n + 1) 4-byte CPs followed by n 8-byte PCDs => 4*(n+1) + 8*n = 12*n + 4
        val n = (avail - 4) / 12
        if (n <= 0) return emptyList()

        val pieces = ArrayList<Piece>(n)
        val pcdBase = plcStart + (n + 1) * 4
        for (i in 0 until n) {
            val cpStart = Ole2CompoundFile.readInt32LE(table, plcStart + i * 4)
            val cpEnd = Ole2CompoundFile.readInt32LE(table, plcStart + (i + 1) * 4)
            if (cpEnd <= cpStart) continue
            val pcdOff = pcdBase + i * 8
            if (pcdOff + 8 > plcEnd) break
            val rawFc = Ole2CompoundFile.readUInt32LE(table, pcdOff + 2)
            val isCompressed = (rawFc and 0x40000000L) != 0L
            val fcVal = rawFc and 0x3FFFFFFFL
            val byteOffset = if (isCompressed) (fcVal / 2L).toInt() else fcVal.toInt()
            pieces.add(Piece(cpStart, cpEnd, byteOffset, isCompressed))
        }
        return pieces
    }

    private fun parseChpxFkps(
        wordDoc: ByteArray,
        table: ByteArray,
        fcBte: Int,
        lcbBte: Int
    ): List<ChpInterval> {
        if (table.isEmpty() || fcBte < 0 || lcbBte < 12 || fcBte >= table.size) return emptyList()
        val end = (fcBte + lcbBte).coerceAtMost(table.size)
        val n = (end - fcBte - 4) / 8
        if (n <= 0) return emptyList()

        val result = ArrayList<ChpInterval>(n * 8)
        val pnBase = fcBte + (n + 1) * 4
        for (i in 0 until n) {
            val pnRaw = Ole2CompoundFile.readInt32LE(table, pnBase + i * 4)
            val pn = pnRaw and 0x003FFFFF
            val pageOff = pn * 512
            if (pageOff < 0 || pageOff + 512 > wordDoc.size) continue

            val crun = wordDoc[pageOff + 511].toInt() and 0xFF
            if (crun <= 0 || 4 * (crun + 1) + crun > 511) continue
            val rgbBase = pageOff + 4 * (crun + 1)

            for (r in 0 until crun) {
                val fcStart = Ole2CompoundFile.readInt32LE(wordDoc, pageOff + r * 4)
                val fcEnd = Ole2CompoundFile.readInt32LE(wordDoc, pageOff + (r + 1) * 4)
                if (fcEnd <= fcStart) continue
                val bOffset = wordDoc[rgbBase + r].toInt() and 0xFF
                val props = ChpProps()
                if (bOffset > 0) {
                    val chpxOff = pageOff + bOffset * 2
                    if (chpxOff < pageOff + 511) {
                        val cb = wordDoc[chpxOff].toInt() and 0xFF
                        val grpStart = chpxOff + 1
                        val grpEnd = (grpStart + cb).coerceAtMost(pageOff + 511)
                        applyChpSprms(wordDoc, grpStart, grpEnd, props)
                    }
                }
                result.add(ChpInterval(fcStart, fcEnd, props))
            }
        }
        result.sortBy { it.fcStart }
        return result
    }

    private fun parsePapxFkps(
        wordDoc: ByteArray,
        table: ByteArray,
        dataStream: ByteArray,
        fcBte: Int,
        lcbBte: Int
    ): List<PapInterval> {
        if (table.isEmpty() || fcBte < 0 || lcbBte < 12 || fcBte >= table.size) return emptyList()
        val end = (fcBte + lcbBte).coerceAtMost(table.size)
        val n = (end - fcBte - 4) / 8
        if (n <= 0) return emptyList()

        val result = ArrayList<PapInterval>(n * 8)
        val pnBase = fcBte + (n + 1) * 4
        for (i in 0 until n) {
            val pnRaw = Ole2CompoundFile.readInt32LE(table, pnBase + i * 4)
            val pn = pnRaw and 0x003FFFFF
            val pageOff = pn * 512
            if (pageOff < 0 || pageOff + 512 > wordDoc.size) continue

            val cpara = wordDoc[pageOff + 511].toInt() and 0xFF
            if (cpara <= 0 || 4 * (cpara + 1) + cpara * 13 > 511) continue
            val bxBase = pageOff + 4 * (cpara + 1)

            for (p in 0 until cpara) {
                val fcStart = Ole2CompoundFile.readInt32LE(wordDoc, pageOff + p * 4)
                val fcEnd = Ole2CompoundFile.readInt32LE(wordDoc, pageOff + (p + 1) * 4)
                if (fcEnd <= fcStart) continue
                val bOffset = wordDoc[bxBase + p * 13].toInt() and 0xFF
                val props = PapProps()
                if (bOffset > 0) {
                    val papxOff = pageOff + bOffset * 2
                    if (papxOff < pageOff + 511) {
                        val cb = wordDoc[papxOff].toInt() and 0xFF
                        val grpStart: Int
                        val grpLen: Int
                        if (cb == 0) {
                            if (papxOff + 1 >= pageOff + 511) continue
                            val cb2 = wordDoc[papxOff + 1].toInt() and 0xFF
                            grpStart = papxOff + 2
                            grpLen = cb2 * 2
                        } else {
                            grpStart = papxOff + 1
                            grpLen = cb * 2 - 1
                        }
                        val grpEnd = (grpStart + grpLen).coerceAtMost(pageOff + 511)
                        if (grpStart + 2 <= grpEnd) {
                            props.istd = Ole2CompoundFile.readUInt16LE(wordDoc, grpStart)
                            applyPapSprms(wordDoc, grpStart + 2, grpEnd, dataStream, props, depth = 0)
                        }
                    }
                }
                result.add(PapInterval(fcStart, fcEnd, props))
            }
        }
        result.sortBy { it.fcStart }
        return result
    }

    private fun sprmOperandSize(buf: ByteArray, sprm: Int, operandOff: Int, end: Int): Int {
        val spra = (sprm ushr 13) and 0x07
        return when (spra) {
            0, 1 -> 1
            2, 4, 5 -> 2
            3 -> 4
            7 -> 3
            6 -> {
                if (operandOff >= end) return end - operandOff
                when (sprm) {
                    0xD608 -> { // sprmTDefTable: 2-byte cb = total operand bytes minus 1
                        if (operandOff + 2 > end) return end - operandOff
                        Ole2CompoundFile.readUInt16LE(buf, operandOff) + 1
                    }
                    0xC615 -> { // sprmPChgTabs
                        val cb = buf[operandOff].toInt() and 0xFF
                        if (cb != 255) {
                            1 + cb
                        } else {
                            if (operandOff + 2 > end) return end - operandOff
                            val delCount = buf[operandOff + 1].toInt() and 0xFF
                            val addIdx = operandOff + 2 + delCount * 4
                            if (addIdx >= end) return end - operandOff
                            val addCount = buf[addIdx].toInt() and 0xFF
                            3 + delCount * 4 + addCount * 3
                        }
                    }
                    else -> 1 + (buf[operandOff].toInt() and 0xFF)
                }
            }
            else -> 1
        }
    }

    private fun applyChpSprms(buf: ByteArray, start: Int, end: Int, props: ChpProps) {
        var pos = start
        while (pos + 2 <= end) {
            val sprm = Ole2CompoundFile.readUInt16LE(buf, pos)
            val opOff = pos + 2
            val opLen = sprmOperandSize(buf, sprm, opOff, end)
            if (opLen < 0 || opOff + opLen > end) break

            when (sprm) {
                0x0800 -> props.deleted = evalToggle(buf[opOff].toInt() and 0xFF, props.deleted)
                0x6A03 -> props.fcPic = Ole2CompoundFile.readInt32LE(buf, opOff)
                0x0806 -> props.fData = (buf[opOff].toInt() and 0xFF) != 0
                0x080A -> props.fOle2 = (buf[opOff].toInt() and 0xFF) != 0
                0x0835 -> props.bold = evalToggle(buf[opOff].toInt() and 0xFF, props.bold)
                0x0836 -> props.italic = evalToggle(buf[opOff].toInt() and 0xFF, props.italic)
                0x083C -> props.vanished = evalToggle(buf[opOff].toInt() and 0xFF, props.vanished)
                0x2A3E -> props.underline = (buf[opOff].toInt() and 0xFF) != 0
                0x2A42 -> {
                    val ico = buf[opOff].toInt() and 0xFF
                    if (ico in WORD_ICO_COLORS.indices) props.color = WORD_ICO_COLORS[ico]
                }
                0x4A43 -> {
                    val halfPts = Ole2CompoundFile.readUInt16LE(buf, opOff)
                    if (halfPts in 6..144) props.fontSizePt = (halfPts / 2f).coerceIn(7f, 36f)
                }
                0x0855 -> props.fSpec = evalToggle(buf[opOff].toInt() and 0xFF, props.fSpec)
                0x6870 -> { // sprmCCv: COLORREF (R, G, B, fAuto)
                    val r = buf[opOff].toInt() and 0xFF
                    val g = buf[opOff + 1].toInt() and 0xFF
                    val b = buf[opOff + 2].toInt() and 0xFF
                    val fAuto = buf[opOff + 3].toInt() and 0xFF
                    if (fAuto != 0xFF && !(r > 245 && g > 245 && b > 245)) {
                        props.color = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
            pos = opOff + opLen
        }
    }

    private fun applyPapSprms(
        buf: ByteArray,
        start: Int,
        end: Int,
        dataStream: ByteArray,
        props: PapProps,
        depth: Int
    ) {
        if (depth > 4) return
        var pos = start
        while (pos + 2 <= end) {
            val sprm = Ole2CompoundFile.readUInt16LE(buf, pos)
            val opOff = pos + 2
            val opLen = sprmOperandSize(buf, sprm, opOff, end)
            if (opLen < 0 || opOff + opLen > end) break

            when (sprm) {
                0x4600 -> props.istd = Ole2CompoundFile.readUInt16LE(buf, opOff)
                0x2403, 0x2461 -> { // sprmPJc80, sprmPJc
                    val jc = buf[opOff].toInt() and 0xFF
                    props.alignment = when (jc) {
                        1 -> Layout.Alignment.ALIGN_CENTER
                        2 -> Layout.Alignment.ALIGN_OPPOSITE
                        else -> Layout.Alignment.ALIGN_NORMAL
                    }
                }
                0x2407 -> props.pageBreakBefore = (buf[opOff].toInt() and 0xFF) != 0
                0xA413 -> {
                    val twips = Ole2CompoundFile.readUInt16LE(buf, opOff)
                    props.spaceBeforePt = (twips / 20f).coerceIn(0f, 36f)
                }
                0xA414 -> {
                    val twips = Ole2CompoundFile.readUInt16LE(buf, opOff)
                    props.spaceAfterPt = (twips / 20f).coerceIn(0f, 24f)
                }
                0x2416 -> props.fInTable = (buf[opOff].toInt() and 0xFF) != 0
                0x2417 -> props.fTtp = (buf[opOff].toInt() and 0xFF) != 0
                0x2640 -> props.outlineLevel = buf[opOff].toInt() and 0xFF
                0x6649 -> { // sprmPItap
                    val itap = Ole2CompoundFile.readInt32LE(buf, opOff)
                    props.tableDepth = itap.coerceAtLeast(0)
                    if (itap > 0) props.fInTable = true
                }
                0x6646, 0x646B -> { // sprmPHugePapx, sprmPTableProps -> PrcData in Data stream
                    val dataOff = Ole2CompoundFile.readInt32LE(buf, opOff)
                    if (dataOff >= 0 && dataOff + 2 <= dataStream.size) {
                        val cb = Ole2CompoundFile.readUInt16LE(dataStream, dataOff)
                        val subStart = dataOff + 2
                        val subEnd = (subStart + cb).coerceAtMost(dataStream.size)
                        applyPapSprms(dataStream, subStart, subEnd, dataStream, props, depth + 1)
                    }
                }
            }
            pos = opOff + opLen
        }
    }

    private fun evalToggle(operand: Int, current: Boolean): Boolean = when (operand) {
        0 -> false
        1 -> true
        0x80 -> current
        0x81 -> !current
        else -> operand != 0
    }

    private fun findChpForFc(intervals: List<ChpInterval>, fc: Int): ChpProps? {
        if (intervals.isEmpty()) return null
        var lo = 0
        var hi = intervals.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val iv = intervals[mid]
            when {
                fc < iv.fcStart -> hi = mid - 1
                fc >= iv.fcEnd -> lo = mid + 1
                else -> return iv.props
            }
        }
        return null
    }

    private fun findPapForFc(intervals: List<PapInterval>, fc: Int): PapProps? {
        if (intervals.isEmpty()) return null
        var lo = 0
        var hi = intervals.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val iv = intervals[mid]
            when {
                fc < iv.fcStart -> hi = mid - 1
                fc >= iv.fcEnd -> lo = mid + 1
                else -> return iv.props
            }
        }
        return null
    }

    private fun extractStoryRange(
        wordDoc: ByteArray,
        dataStream: ByteArray,
        pieces: List<Piece>,
        chpIntervals: List<ChpInterval>,
        papIntervals: List<PapInterval>,
        bstore: List<ExtractedImage?>,
        spaImagesByCp: Map<Int, ExtractedImage>,
        cpStart: Int,
        cpEnd: Int,
        outBlocks: MutableList<DocxBlock>,
        onImagePlaced: (cp: Int, bytes: ByteArray) -> Unit
    ) {
        // Track paragraph & table state
        var curElements = mutableListOf<InlineElement>()
        var curTextBuf = StringBuilder()
        var curRunStyle: ChpProps? = null

        val tableRows = mutableListOf<List<TableCell>>()
        var curRowCells = mutableListOf<TableCell>()
        var curCellParagraphs = mutableListOf<DocxBlock.Paragraph>()

        // Nested Word field state (\u0013 begin, \u0014 separator, \u0015 end)
        val fieldInCodeStack = ArrayDeque<Boolean>()

        fun flushRunText(headingSize: Float = 0f, headingBold: Boolean = false) {
            if (curTextBuf.isEmpty()) return
            val style = curRunStyle
            val fontSize = if (style != null && style.fontSizePt != 10.5f) {
                style.fontSizePt
            } else if (headingSize > 0f) {
                headingSize
            } else {
                style?.fontSizePt ?: 10.5f
            }
            curElements.add(
                InlineElement.TextRun(
                    text = curTextBuf.toString(),
                    fontSizePt = fontSize,
                    bold = (style?.bold == true) || headingBold,
                    italic = style?.italic == true,
                    underline = style?.underline == true,
                    color = style?.color ?: COLOR_BLACK
                )
            )
            curTextBuf = StringBuilder()
        }

        fun flushPendingTable() {
            if (curCellParagraphs.isNotEmpty()) {
                curRowCells.add(TableCell(curCellParagraphs.toList(), 1))
                curCellParagraphs = mutableListOf()
            }
            if (curRowCells.isNotEmpty()) {
                tableRows.add(curRowCells.toList())
                curRowCells = mutableListOf()
            }
            if (tableRows.isNotEmpty()) {
                outBlocks.add(DocxBlock.Table(tableRows.toList()))
                tableRows.clear()
            }
        }

        fun buildCurrentParagraph(pap: PapProps?): DocxBlock.Paragraph {
            val (hSize, hBold) = headingStyleFor(pap)
            flushRunText(hSize, hBold)
            val elems = if (hSize > 0f) {
                curElements.map { el ->
                    if (el is InlineElement.TextRun && el.fontSizePt == 10.5f) {
                        el.copy(fontSizePt = hSize, bold = el.bold || hBold)
                    } else {
                        el
                    }
                }
            } else {
                curElements.toList()
            }
            curElements = mutableListOf()
            curRunStyle = null
            return DocxBlock.Paragraph(
                alignment = pap?.alignment ?: Layout.Alignment.ALIGN_NORMAL,
                spaceBeforePt = pap?.spaceBeforePt ?: if (hSize > 0f) 6f else 0f,
                spaceAfterPt = pap?.spaceAfterPt ?: if (hSize > 0f) 5f else 5f,
                pageBreakBefore = pap?.pageBreakBefore == true,
                elements = elems
            )
        }

        fun appendStyledChar(ch: Char, style: ChpProps?) {
            val sameStyle = (curRunStyle == null && style == null) ||
                (curRunStyle != null && style != null &&
                    curRunStyle!!.bold == style.bold &&
                    curRunStyle!!.italic == style.italic &&
                    curRunStyle!!.underline == style.underline &&
                    curRunStyle!!.fontSizePt == style.fontSizePt &&
                    curRunStyle!!.color == style.color)
            if (!sameStyle && curTextBuf.isNotEmpty()) {
                flushRunText()
            }
            curRunStyle = style
            curTextBuf.append(ch)
        }

        val inlinePicCache = HashMap<Int, ExtractedImage?>()

        for (piece in pieces) {
            if (piece.cpEnd <= cpStart) continue
            if (piece.cpStart >= cpEnd) break

            val fromCp = maxOf(piece.cpStart, cpStart)
            val toCp = minOf(piece.cpEnd, cpEnd)
            val stride = piece.stride

            for (cp in fromCp until toCp) {
                val fc = piece.byteOffset + (cp - piece.cpStart) * stride
                if (fc < 0 || fc + stride > wordDoc.size) break

                val ch: Char = if (piece.isCompressed) {
                    val b = wordDoc[fc].toInt() and 0xFF
                    if (b in 0x80..0x9F) CP1252_HIGH[b - 0x80] else b.toChar()
                } else {
                    Ole2CompoundFile.readUInt16LE(wordDoc, fc).toChar()
                }

                val chp = findChpForFc(chpIntervals, fc)

                // Handle Word field delimiters first (even inside fields)
                when (ch) {
                    '\u0013' -> {
                        fieldInCodeStack.addLast(true)
                        continue
                    }
                    '\u0014' -> {
                        if (fieldInCodeStack.isNotEmpty()) {
                            fieldInCodeStack.removeLast()
                            fieldInCodeStack.addLast(false)
                        }
                        continue
                    }
                    '\u0015' -> {
                        if (fieldInCodeStack.isNotEmpty()) {
                            fieldInCodeStack.removeLast()
                        }
                        continue
                    }
                }

                // Skip hidden field instructions (e.g. HYPERLINK "...", EMBED ..., PAGEREF ...)
                if (fieldInCodeStack.any { it }) {
                    continue
                }

                // Skip tracked-deleted text or vanished non-object text
                if (chp?.deleted == true) continue
                if (chp?.vanished == true && ch != '\u0001' && ch != '\u0008' && ch != '\r' && ch != '\u0007') {
                    continue
                }

                // Check floating shape anchored at this CP (typically \u0008, also guard any CP in PlcSpaMom)
                val spaImg = spaImagesByCp[cp]
                if (spaImg != null) {
                    flushRunText()
                    curElements.add(InlineElement.ImageRun(spaImg.name, spaImg.bytes, spaImg.widthPt, spaImg.heightPt))
                    onImagePlaced(cp, spaImg.bytes)
                    if (ch == '\u0008') continue
                }

                when (ch) {
                    '\u0001' -> {
                        if (chp != null && chp.fSpec && !chp.fData && chp.fcPic >= 0) {
                            val pic = inlinePicCache.getOrPut(chp.fcPic) {
                                extractInlinePicture(dataStream, wordDoc, bstore, chp.fcPic)
                            }
                            if (pic != null) {
                                flushRunText()
                                curElements.add(InlineElement.ImageRun(pic.name, pic.bytes, pic.widthPt, pic.heightPt))
                                onImagePlaced(cp, pic.bytes)
                            }
                        }
                    }

                    '\u0008' -> {
                        // Drawing anchor already handled via spaImagesByCp above
                    }

                    '\u0007' -> {
                        // Cell mark or Table Terminating Paragraph (TTP) row mark
                        val pap = findPapForFc(papIntervals, fc)
                        val isRowEnd = pap?.fTtp == true ||
                            (pap == null && curTextBuf.isEmpty() && curElements.isEmpty() && curRowCells.isNotEmpty())
                        if (isRowEnd) {
                            if (curCellParagraphs.isNotEmpty() || curTextBuf.isNotEmpty() || curElements.isNotEmpty()) {
                                val lastPara = buildCurrentParagraph(pap)
                                if (lastPara.elements.isNotEmpty()) curCellParagraphs.add(lastPara)
                                if (curCellParagraphs.isNotEmpty()) {
                                    curRowCells.add(TableCell(curCellParagraphs.toList(), 1))
                                    curCellParagraphs = mutableListOf()
                                }
                            }
                            if (curRowCells.isNotEmpty()) {
                                tableRows.add(curRowCells.toList())
                                curRowCells = mutableListOf()
                            }
                        } else {
                            val para = buildCurrentParagraph(pap)
                            curCellParagraphs.add(para)
                            curRowCells.add(TableCell(curCellParagraphs.toList(), 1))
                            curCellParagraphs = mutableListOf()
                        }
                    }

                    '\r' -> {
                        val pap = findPapForFc(papIntervals, fc)
                        val para = buildCurrentParagraph(pap)
                        if (pap?.fInTable == true || curRowCells.isNotEmpty() || curCellParagraphs.isNotEmpty()) {
                            if (pap?.fInTable == true) {
                                curCellParagraphs.add(para)
                            } else {
                                flushPendingTable()
                                outBlocks.add(para)
                            }
                        } else {
                            flushPendingTable()
                            outBlocks.add(para)
                        }
                    }

                    '\u000C' -> {
                        // Page / section break
                        val pap = findPapForFc(papIntervals, fc)
                        if (curTextBuf.isNotEmpty() || curElements.isNotEmpty()) {
                            val para = buildCurrentParagraph(pap)
                            flushPendingTable()
                            outBlocks.add(para)
                        } else {
                            flushPendingTable()
                        }
                        outBlocks.add(DocxBlock.PageBreak)
                    }

                    '\u000B' -> appendStyledChar('\n', chp)
                    '\t' -> {
                        appendStyledChar(' ', chp)
                        appendStyledChar(' ', chp)
                        appendStyledChar(' ', chp)
                        appendStyledChar(' ', chp)
                    }
                    '\u001E' -> appendStyledChar('-', chp)
                    '\u00A0' -> appendStyledChar(' ', chp)
                    '\u001F', '\u0000' -> Unit
                    else -> {
                        if (ch.code >= 0x20) {
                            appendStyledChar(ch, chp)
                        }
                    }
                }
            }
        }

        // Flush any remaining content
        if (curTextBuf.isNotEmpty() || curElements.isNotEmpty()) {
            val para = buildCurrentParagraph(null)
            if (curRowCells.isNotEmpty() || curCellParagraphs.isNotEmpty()) {
                curCellParagraphs.add(para)
            } else {
                outBlocks.add(para)
            }
        }
        flushPendingTable()
    }

    private fun headingStyleFor(pap: PapProps?): Pair<Float, Boolean> {
        if (pap == null) return 0f to false
        return when {
            pap.istd == 1 || pap.outlineLevel == 0 -> 15.5f to true
            pap.istd == 2 || pap.outlineLevel == 1 -> 13.5f to true
            pap.istd == 3 || pap.outlineLevel == 2 -> 12f to true
            else -> 0f to false
        }
    }

    // ============================================================================================
    // 1b. MS-DOC Inline Picture (PICF) & OfficeArt Drawing (DggInfo / BStore / PlcSpaMom) Parser
    // ============================================================================================

    private data class OfficeArtResult(
        val bstore: List<ExtractedImage?>,
        val mainSpidToPib: Map<Int, Int>,
        val headerPibs: Set<Int>
    )

    private fun extractInlinePicture(
        dataStream: ByteArray,
        wordDoc: ByteArray,
        bstore: List<ExtractedImage?>,
        fcPic: Int
    ): ExtractedImage? {
        if (fcPic < 0 || fcPic + 68 > dataStream.size) return null
        val lcb = Ole2CompoundFile.readInt32LE(dataStream, fcPic)
        val cbHeader = Ole2CompoundFile.readUInt16LE(dataStream, fcPic + 4)
        val mm = Ole2CompoundFile.readInt16LE(dataStream, fcPic + 6)
        val dxaGoal = Ole2CompoundFile.readUInt16LE(dataStream, fcPic + 28)
        val dyaGoal = Ole2CompoundFile.readUInt16LE(dataStream, fcPic + 30)
        val mx = Ole2CompoundFile.readUInt16LE(dataStream, fcPic + 32).let { if (it in 1..10000) it else 1000 }
        val my = Ole2CompoundFile.readUInt16LE(dataStream, fcPic + 34).let { if (it in 1..10000) it else 1000 }

        val widthPt = if (dxaGoal > 0) (dxaGoal * (mx / 1000f)) / 20f else null
        val heightPt = if (dyaGoal > 0) (dyaGoal * (my / 1000f)) / 20f else null

        if (cbHeader < 68 || fcPic + cbHeader >= dataStream.size) return null
        val picEnd = if (lcb > cbHeader) (fcPic + lcb).coerceAtMost(dataStream.size) else dataStream.size
        var payloadStart = fcPic + cbHeader

        // MM_SHAPEFILE (0x66) prefixes a 1-byte length + filename before OfficeArt SpContainer
        if (mm == 0x0066 && payloadStart < picEnd) {
            val cchName = dataStream[payloadStart].toInt() and 0xFF
            payloadStart = (payloadStart + 1 + cchName).coerceAtMost(picEnd)
        }

        // First try OfficeArt record traversal (SpContainer / FBSE / Blip / BStore pib)
        val foundFromArt = findFirstBlipInOfficeArtRange(
            buf = dataStream,
            start = payloadStart,
            end = picEnd,
            namePrefix = "inline_$fcPic",
            wordDoc = wordDoc,
            bstore = bstore
        )
        if (foundFromArt != null) {
            return foundFromArt.copy(widthPt = widthPt, heightPt = heightPt)
        }

        // Direct legacy WMF (mm == 8) or raw raster payload
        val rawLen = picEnd - payloadStart
        if (rawLen >= 16) {
            val rawSlice = dataStream.copyOfRange(payloadStart, picEnd)
            if (isDirectRasterImage(rawSlice)) {
                return ExtractedImage("inline_$fcPic.img", rawSlice, widthPt, heightPt)
            }
            if (mm == 8) {
                extractBitmapFromWmf(rawSlice)?.let { bmp ->
                    return ExtractedImage("inline_${fcPic}.bmp", bmp, widthPt, heightPt)
                }
            }
        }
        return null
    }

    private fun parseOfficeArtContent(
        table: ByteArray,
        fcDggInfo: Int,
        lcbDggInfo: Int,
        wordDoc: ByteArray
    ): OfficeArtResult {
        if (fcDggInfo < 0 || lcbDggInfo < 8 || fcDggInfo >= table.size) {
            return OfficeArtResult(emptyList(), emptyMap(), emptySet())
        }
        val end = (fcDggInfo + lcbDggInfo).coerceAtMost(table.size)
        val bstore = mutableListOf<ExtractedImage?>()
        val mainSpidToPib = mutableMapOf<Int, Int>()
        val headerPibs = mutableSetOf<Int>()

        var pos = fcDggInfo
        // First record should be OfficeArtDggContainer (0xF000)
        if (pos + 8 <= end) {
            val recType = Ole2CompoundFile.readUInt16LE(table, pos + 2)
            val recLen = Ole2CompoundFile.readUInt32LE(table, pos + 4).toInt().coerceAtLeast(0)
            if (recType == 0xF000) {
                val dggEnd = (pos + 8 + recLen).coerceAtMost(end)
                parseDggContainer(table, pos + 8, dggEnd, wordDoc, bstore)
                pos = dggEnd
            }
        }

        // Subsequent entries: 1-byte drawing type (0 = Main Doc, 1 = Header Doc) + OfficeArtDgContainer (0xF002)
        while (pos + 9 <= end) {
            val dgKind = table[pos].toInt() and 0xFF
            val nextType = Ole2CompoundFile.readUInt16LE(table, pos + 3)
            if (nextType == 0xF002) {
                val recLen = Ole2CompoundFile.readUInt32LE(table, pos + 5).toInt().coerceAtLeast(0)
                val dgStart = pos + 9
                val dgEnd = (dgStart + recLen).coerceAtMost(end)
                if (dgKind == 0) {
                    collectShapesInDgContainer(table, dgStart, dgEnd, mainSpidToPib, null)
                } else {
                    collectShapesInDgContainer(table, dgStart, dgEnd, null, headerPibs)
                }
                pos = dgEnd
            } else {
                // Handle case without 1-byte prefix if any writer omitted it
                val curType = Ole2CompoundFile.readUInt16LE(table, pos + 2)
                if (curType == 0xF002) {
                    val recLen = Ole2CompoundFile.readUInt32LE(table, pos + 4).toInt().coerceAtLeast(0)
                    val dgStart = pos + 8
                    val dgEnd = (dgStart + recLen).coerceAtMost(end)
                    collectShapesInDgContainer(table, dgStart, dgEnd, mainSpidToPib, null)
                    pos = dgEnd
                } else {
                    break
                }
            }
        }

        return OfficeArtResult(bstore, mainSpidToPib, headerPibs)
    }

    private fun parseDggContainer(
        buf: ByteArray,
        start: Int,
        end: Int,
        wordDoc: ByteArray,
        outBstore: MutableList<ExtractedImage?>
    ) {
        var pos = start
        while (pos + 8 <= end) {
            val recType = Ole2CompoundFile.readUInt16LE(buf, pos + 2)
            val recLen = Ole2CompoundFile.readUInt32LE(buf, pos + 4).toInt().coerceAtLeast(0)
            val recDataStart = pos + 8
            val recEnd = (recDataStart + recLen).coerceAtMost(end)

            if (recType == 0xF001) { // OfficeArtBStoreContainer
                var bpos = recDataStart
                var idx = 1
                while (bpos + 8 <= recEnd) {
                    val bType = Ole2CompoundFile.readUInt16LE(buf, bpos + 2)
                    val bLen = Ole2CompoundFile.readUInt32LE(buf, bpos + 4).toInt().coerceAtLeast(0)
                    val bDataStart = bpos + 8
                    val bEnd = (bDataStart + bLen).coerceAtMost(recEnd)
                    if (bType == 0xF007) { // OfficeArtFBSE
                        outBstore.add(parseFbse(buf, bDataStart, bEnd, wordDoc, idx))
                        idx++
                    }
                    bpos = bEnd
                }
            }
            pos = recEnd
        }
    }

    private fun parseFbse(
        buf: ByteArray,
        start: Int,
        end: Int,
        wordDoc: ByteArray,
        index: Int
    ): ExtractedImage? {
        if (start + 36 > end) return null
        val foDelay = Ole2CompoundFile.readInt32LE(buf, start + 28)
        val cbName = buf[start + 33].toInt() and 0xFF
        val inlineStart = start + 36 + cbName

        // 1. Check inline Blip embedded right inside the FBSE record
        if (inlineStart + 8 <= end) {
            extractBlipRecord(buf, inlineStart, end, "bstore_$index")?.let { return it }
        }
        // 2. Otherwise read Blip from WordDocument stream at foDelay
        if (foDelay >= 0 && foDelay + 8 <= wordDoc.size) {
            extractBlipRecord(wordDoc, foDelay, wordDoc.size, "bstore_$index")?.let { return it }
        }
        return null
    }

    private fun collectShapesInDgContainer(
        buf: ByteArray,
        start: Int,
        end: Int,
        spidToPib: MutableMap<Int, Int>?,
        pibSink: MutableSet<Int>?
    ) {
        var pos = start
        while (pos + 8 <= end) {
            val verAndInst = Ole2CompoundFile.readUInt16LE(buf, pos)
            val recVer = verAndInst and 0x000F
            val recType = Ole2CompoundFile.readUInt16LE(buf, pos + 2)
            val recLen = Ole2CompoundFile.readUInt32LE(buf, pos + 4).toInt().coerceAtLeast(0)
            val dataStart = pos + 8
            val recEnd = (dataStart + recLen).coerceAtMost(end)

            if (recType == 0xF004) { // OfficeArtSpContainer
                parseSpContainer(buf, dataStart, recEnd, spidToPib, pibSink)
            } else if (recVer == 0x000F) { // Container (SpgrContainer 0xF003, etc.)
                collectShapesInDgContainer(buf, dataStart, recEnd, spidToPib, pibSink)
            }
            pos = recEnd
        }
    }

    private fun parseSpContainer(
        buf: ByteArray,
        start: Int,
        end: Int,
        spidToPib: MutableMap<Int, Int>?,
        pibSink: MutableSet<Int>?
    ) {
        var spid = -1
        var pib = -1
        var pos = start
        while (pos + 8 <= end) {
            val verAndInst = Ole2CompoundFile.readUInt16LE(buf, pos)
            val recInst = (verAndInst ushr 4) and 0x0FFF
            val recType = Ole2CompoundFile.readUInt16LE(buf, pos + 2)
            val recLen = Ole2CompoundFile.readUInt32LE(buf, pos + 4).toInt().coerceAtLeast(0)
            val dataStart = pos + 8
            val recEnd = (dataStart + recLen).coerceAtMost(end)

            when (recType) {
                0xF00A -> { // OfficeArtFSP
                    if (dataStart + 4 <= recEnd) {
                        spid = Ole2CompoundFile.readInt32LE(buf, dataStart)
                    }
                }
                0xF00B, 0xF121, 0xF122 -> { // OfficeArtFOPT / SecondaryFOPT / TertiaryFOPT
                    val maxProps = ((recEnd - dataStart) / 6).coerceAtMost(recInst)
                    for (i in 0 until maxProps) {
                        val propOff = dataStart + i * 6
                        val propId = Ole2CompoundFile.readUInt16LE(buf, propOff) and 0x3FFF
                        val propVal = Ole2CompoundFile.readInt32LE(buf, propOff + 2)
                        if (propId == 0x0104 && propVal > 0) { // pib (1-based BStore index)
                            pib = propVal
                        }
                    }
                }
            }
            pos = recEnd
        }
        if (pib > 0) {
            if (spid > 0 && spidToPib != null) spidToPib[spid] = pib
            pibSink?.add(pib)
        }
    }

    private fun parsePlcSpaMom(
        table: ByteArray,
        fcPlcSpa: Int,
        lcbPlcSpa: Int,
        officeArt: OfficeArtResult
    ): Map<Int, Pair<Int, ExtractedImage>> {
        if (fcPlcSpa < 0 || lcbPlcSpa < 34 || fcPlcSpa >= table.size) return emptyMap()
        val end = (fcPlcSpa + lcbPlcSpa).coerceAtMost(table.size)
        // (n + 1) 4-byte CPs + n 26-byte FSPA structs => 30*n + 4
        val n = (end - fcPlcSpa - 4) / 30
        if (n <= 0) return emptyMap()

        val map = linkedMapOf<Int, Pair<Int, ExtractedImage>>()
        val fspaBase = fcPlcSpa + (n + 1) * 4
        for (i in 0 until n) {
            val cp = Ole2CompoundFile.readInt32LE(table, fcPlcSpa + i * 4)
            val off = fspaBase + i * 26
            if (off + 20 > end) break
            val spid = Ole2CompoundFile.readInt32LE(table, off)
            val xaLeft = Ole2CompoundFile.readInt32LE(table, off + 4)
            val yaTop = Ole2CompoundFile.readInt32LE(table, off + 8)
            val xaRight = Ole2CompoundFile.readInt32LE(table, off + 12)
            val yaBottom = Ole2CompoundFile.readInt32LE(table, off + 16)

            val pib = officeArt.mainSpidToPib[spid] ?: continue
            val bstoreImg = officeArt.bstore.getOrNull(pib - 1) ?: continue
            val wTwips = xaRight - xaLeft
            val hTwips = yaBottom - yaTop
            val widthPt = if (wTwips > 40) wTwips / 20f else bstoreImg.widthPt
            val heightPt = if (hTwips > 40) hTwips / 20f else bstoreImg.heightPt
            map[cp] = pib to bstoreImg.copy(widthPt = widthPt, heightPt = heightPt)
        }
        return map
    }

    private fun findFirstBlipInOfficeArtRange(
        buf: ByteArray,
        start: Int,
        end: Int,
        namePrefix: String,
        wordDoc: ByteArray,
        bstore: List<ExtractedImage?>
    ): ExtractedImage? {
        var pos = start
        var fallbackPib = -1
        while (pos + 8 <= end) {
            val verAndInst = Ole2CompoundFile.readUInt16LE(buf, pos)
            val recVer = verAndInst and 0x000F
            val recInst = (verAndInst ushr 4) and 0x0FFF
            val recType = Ole2CompoundFile.readUInt16LE(buf, pos + 2)
            val recLen = Ole2CompoundFile.readUInt32LE(buf, pos + 4).toInt()
            if (recLen < 0 || pos + 8L + recLen > end.toLong()) break
            val dataStart = pos + 8
            val recEnd = dataStart + recLen

            when {
                isBlipRecordType(recType) -> {
                    extractBlipRecord(buf, pos, recEnd, namePrefix)?.let { return it }
                }
                recType == 0xF007 -> { // FBSE
                    if (dataStart + 36 <= recEnd) {
                        val foDelay = Ole2CompoundFile.readInt32LE(buf, dataStart + 28)
                        val cbName = buf[dataStart + 33].toInt() and 0xFF
                        val inner = dataStart + 36 + cbName
                        if (inner + 8 <= recEnd) {
                            extractBlipRecord(buf, inner, recEnd, namePrefix)?.let { return it }
                        }
                        if (foDelay >= 0 && foDelay + 8 <= wordDoc.size) {
                            extractBlipRecord(wordDoc, foDelay, wordDoc.size, namePrefix)?.let { return it }
                        }
                    }
                }
                recType == 0xF00B || recType == 0xF121 || recType == 0xF122 -> { // FOPT
                    val maxProps = ((recEnd - dataStart) / 6).coerceAtMost(recInst)
                    for (i in 0 until maxProps) {
                        val propOff = dataStart + i * 6
                        val propId = Ole2CompoundFile.readUInt16LE(buf, propOff) and 0x3FFF
                        val propVal = Ole2CompoundFile.readInt32LE(buf, propOff + 2)
                        if (propId == 0x0104 && propVal > 0) fallbackPib = propVal
                    }
                }
                recVer == 0x000F -> {
                    findFirstBlipInOfficeArtRange(buf, dataStart, recEnd, namePrefix, wordDoc, bstore)
                        ?.let { return it }
                }
            }
            pos = recEnd
        }
        if (fallbackPib > 0) {
            return bstore.getOrNull(fallbackPib - 1)
        }
        return null
    }

    private fun isBlipRecordType(recType: Int): Boolean {
        return recType == 0xF01A || recType == 0xF01B || recType == 0xF01C ||
            recType == 0xF01D || recType == 0xF01E || recType == 0xF01F ||
            recType == 0xF029 || recType == 0xF02A
    }

    private fun extractBlipRecord(
        buf: ByteArray,
        offset: Int,
        limit: Int,
        namePrefix: String
    ): ExtractedImage? {
        if (offset < 0 || offset + 8 > limit || limit > buf.size) return null
        val verAndInst = Ole2CompoundFile.readUInt16LE(buf, offset)
        val recInst = (verAndInst ushr 4) and 0x0FFF
        val recType = Ole2CompoundFile.readUInt16LE(buf, offset + 2)
        val recLen = Ole2CompoundFile.readUInt32LE(buf, offset + 4).toInt()
        if (!isBlipRecordType(recType) || recLen <= 16) return null
        val dataStart = offset + 8
        val dataEnd = (dataStart.toLong() + recLen.toLong()).coerceAtMost(limit.toLong()).toInt()

        return when (recType) {
            0xF01D, 0xF02A -> { // JPEG
                val hasTwoUids = recInst == 0x46B || recInst == 0x6E3
                var imgStart = dataStart + (if (hasTwoUids) 33 else 17)
                if (imgStart >= dataEnd) return null
                // Safety check for JPEG SOI marker if header variant differs
                if (imgStart + 2 > dataEnd || buf[imgStart] != 0xFF.toByte() || buf[imgStart + 1] != 0xD8.toByte()) {
                    val soi = indexOfBytes(buf, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()), dataStart, (dataStart + 64).coerceAtMost(dataEnd))
                    if (soi >= 0) imgStart = soi
                }
                if (imgStart >= dataEnd) return null
                ExtractedImage("$namePrefix.jpg", buf.copyOfRange(imgStart, dataEnd))
            }

            0xF01E -> { // PNG
                val hasTwoUids = recInst == 0x6E1
                var imgStart = dataStart + (if (hasTwoUids) 33 else 17)
                if (imgStart >= dataEnd) return null
                val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
                if (imgStart + 4 > dataEnd || !matchesAt(buf, imgStart, pngSig)) {
                    val idx = indexOfBytes(buf, pngSig, dataStart, (dataStart + 64).coerceAtMost(dataEnd))
                    if (idx >= 0) imgStart = idx
                }
                if (imgStart >= dataEnd) return null
                ExtractedImage("$namePrefix.png", buf.copyOfRange(imgStart, dataEnd))
            }

            0xF01F -> { // DIB (BMP without 14-byte BITMAPFILEHEADER)
                val hasTwoUids = recInst == 0x7A9
                val dibStart = dataStart + (if (hasTwoUids) 33 else 17)
                if (dibStart + 40 > dataEnd) return null
                val dib = buf.copyOfRange(dibStart, dataEnd)
                val bmp = wrapDibAsBmp(dib) ?: return null
                ExtractedImage("$namePrefix.bmp", bmp)
            }

            0xF01B -> { // WMF (often wraps META_STRETCHDIB bitmap!)
                val hasTwoUids = recInst == 0x217
                val metaHeaderOff = dataStart + (if (hasTwoUids) 32 else 16)
                val rawMeta = decodeOfficeArtMetafile(buf, metaHeaderOff, dataEnd) ?: return null
                val bmp = extractBitmapFromWmf(rawMeta) ?: return null
                ExtractedImage("$namePrefix.bmp", bmp)
            }

            0xF01A -> { // EMF (often wraps EMR_STRETCHDIBITS / EMR_BITBLT / EMF+ PNG/JPEG!)
                val hasTwoUids = recInst == 0x3D5
                val metaHeaderOff = dataStart + (if (hasTwoUids) 32 else 16)
                val rawMeta = decodeOfficeArtMetafile(buf, metaHeaderOff, dataEnd) ?: return null
                val bmp = extractBitmapFromEmf(rawMeta) ?: return null
                ExtractedImage("$namePrefix.bmp", bmp)
            }

            else -> null
        }
    }

    private fun decodeOfficeArtMetafile(buf: ByteArray, metaHeaderOff: Int, dataEnd: Int): ByteArray? {
        // OfficeArtMetafileHeader is 34 bytes: cb(4), rcBounds(16), ptSize(8), cbSave(4), compression(1), filter(1)
        if (metaHeaderOff + 34 > dataEnd) return null
        val compression = buf[metaHeaderOff + 32].toInt() and 0xFF
        val payloadOff = metaHeaderOff + 34
        val payloadLen = dataEnd - payloadOff
        if (payloadLen <= 0) return null

        return if (compression == 0x00) {
            inflateZlibSafe(buf, payloadOff, payloadLen)
        } else {
            buf.copyOfRange(payloadOff, dataEnd)
        }
    }

    private fun inflateZlibSafe(buf: ByteArray, offset: Int, length: Int, maxOutputBytes: Int = 24 * 1024 * 1024): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(buf, offset, length)
            val out = ByteArrayOutputStream(length.coerceAtMost(262_144))
            val tmp = ByteArray(16384)
            var total = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(tmp)
                if (n <= 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    total += n
                    if (total > maxOutputBytes) return null
                    out.write(tmp, 0, n)
                }
            }
            out.toByteArray().takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    internal fun wrapDibAsBmp(dib: ByteArray): ByteArray? {
        if (dib.size < 40) return null
        val biSize = Ole2CompoundFile.readInt32LE(dib, 0)
        if (biSize < 12 || biSize > dib.size) return null
        val biBitCount = if (biSize >= 40) Ole2CompoundFile.readUInt16LE(dib, 14) else Ole2CompoundFile.readUInt16LE(dib, 10)
        val biCompression = if (biSize >= 40) Ole2CompoundFile.readInt32LE(dib, 16) else 0
        val biClrUsed = if (biSize >= 40) Ole2CompoundFile.readInt32LE(dib, 32) else 0

        val colorTableBytes = when {
            biBitCount in 1..8 -> {
                val entries = if (biClrUsed > 0) biClrUsed else (1 shl biBitCount)
                entries * (if (biSize == 12) 3 else 4)
            }
            biCompression == 3 && biSize == 40 -> 12 // BI_BITFIELDS masks
            else -> 0
        }
        val pixelOffset = 14 + biSize + colorTableBytes
        val fileSize = 14 + dib.size
        val bmp = ByteArray(fileSize)
        bmp[0] = 'B'.code.toByte()
        bmp[1] = 'M'.code.toByte()
        writeInt32LE(bmp, 2, fileSize)
        writeInt32LE(bmp, 10, pixelOffset.coerceAtMost(fileSize))
        System.arraycopy(dib, 0, bmp, 14, dib.size)
        return bmp
    }

    internal fun extractBitmapFromWmf(wmf: ByteArray): ByteArray? {
        if (wmf.size < 18) return null
        var pos = 0
        // Skip optional Aldus Placeable Metafile header (magic 0x9AC6CDD7, 22 bytes)
        if (wmf.size >= 40 && Ole2CompoundFile.readInt32LE(wmf, 0) == 0x9AC6CDD7.toInt()) {
            pos = 22
        }
        // Standard WMF header is 18 bytes
        if (pos + 18 > wmf.size) return null
        val headerWords = Ole2CompoundFile.readUInt16LE(wmf, pos + 2)
        pos += if (headerWords in 9..32) headerWords * 2 else 18

        var bestBmp: ByteArray? = null
        while (pos + 6 <= wmf.size) {
            val rdSizeWords = Ole2CompoundFile.readUInt32LE(wmf, pos)
            val rdFunc = Ole2CompoundFile.readUInt16LE(wmf, pos + 4)
            if (rdFunc == 0x0000 || rdSizeWords < 3L) break
            val recBytes = (rdSizeWords * 2L).coerceAtMost((wmf.size - pos).toLong()).toInt()
            val dibRelOff = when (rdFunc) {
                0x0F43 -> 28 // META_STRETCHDIB
                0x0B41 -> 26 // META_DIBSTRETCHBLT
                0x0940 -> 22 // META_DIBBITBLT
                else -> -1
            }
            if (dibRelOff > 0 && dibRelOff + 40 <= recBytes) {
                val dib = wmf.copyOfRange(pos + dibRelOff, pos + recBytes)
                val bmp = wrapDibAsBmp(dib)
                if (bmp != null && (bestBmp == null || bmp.size > bestBmp.size)) {
                    bestBmp = bmp
                }
            }
            pos += recBytes
        }
        return bestBmp
    }

    internal fun extractBitmapFromEmf(emf: ByteArray): ByteArray? {
        if (emf.size < 88) return null
        var pos = 0
        var bestImg: ByteArray? = null
        while (pos + 8 <= emf.size) {
            val iType = Ole2CompoundFile.readInt32LE(emf, pos)
            val nSize = Ole2CompoundFile.readInt32LE(emf, pos + 4)
            if (nSize < 8 || pos + nSize > emf.size) break

            when (iType) {
                0x00000051 -> { // EMR_STRETCHDIBITS
                    if (nSize >= 80) {
                        val offBmi = Ole2CompoundFile.readInt32LE(emf, pos + 48)
                        val cbBmi = Ole2CompoundFile.readInt32LE(emf, pos + 52)
                        val offBits = Ole2CompoundFile.readInt32LE(emf, pos + 56)
                        val cbBits = Ole2CompoundFile.readInt32LE(emf, pos + 60)
                        assembleEmfDib(emf, pos, nSize, offBmi, cbBmi, offBits, cbBits)?.let { bmp ->
                            if (bestImg == null || bmp.size > bestImg!!.size) bestImg = bmp
                        }
                    }
                }
                0x0000004C -> { // EMR_BITBLT
                    if (nSize >= 100) {
                        val offBmi = Ole2CompoundFile.readInt32LE(emf, pos + 84)
                        val cbBmi = Ole2CompoundFile.readInt32LE(emf, pos + 88)
                        val offBits = Ole2CompoundFile.readInt32LE(emf, pos + 92)
                        val cbBits = Ole2CompoundFile.readInt32LE(emf, pos + 96)
                        assembleEmfDib(emf, pos, nSize, offBmi, cbBmi, offBits, cbBits)?.let { bmp ->
                            if (bestImg == null || bmp.size > bestImg!!.size) bestImg = bmp
                        }
                    }
                }
                0x00000046 -> { // EMR_COMMENT (may contain EMF+ embedded PNG/JPEG!)
                    val pngIdx = indexOfBytes(emf, byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A), pos + 8, pos + nSize)
                    if (pngIdx >= 0) {
                        extractPngAt(emf, pngIdx, pos + nSize)?.let { png ->
                            if (bestImg == null || png.size > bestImg!!.size) bestImg = png
                        }
                    } else {
                        val jpgIdx = indexOfBytes(emf, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()), pos + 8, pos + nSize)
                        if (jpgIdx >= 0) {
                            extractJpegAt(emf, jpgIdx, pos + nSize)?.let { jpg ->
                                if (bestImg == null || jpg.size > bestImg!!.size) bestImg = jpg
                            }
                        }
                    }
                }
                0x0000000E -> break // EMR_EOF
            }
            pos += nSize
        }
        return bestImg
    }

    private fun assembleEmfDib(
        emf: ByteArray,
        recPos: Int,
        recSize: Int,
        offBmi: Int,
        cbBmi: Int,
        offBits: Int,
        cbBits: Int
    ): ByteArray? {
        if (cbBmi < 40 || cbBits <= 0) return null
        if (offBmi < 0 || offBmi + cbBmi > recSize) return null
        if (offBits < 0 || offBits + cbBits > recSize) return null
        val dib = ByteArray(cbBmi + cbBits)
        System.arraycopy(emf, recPos + offBmi, dib, 0, cbBmi)
        System.arraycopy(emf, recPos + offBits, dib, cbBmi, cbBits)
        return wrapDibAsBmp(dib)
    }

    private fun scanRawImagesInStream(
        stream: ByteArray,
        prefix: String,
        seenHashes: MutableSet<Long>,
        out: MutableList<ExtractedImage>
    ) {
        val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val jpgMagic = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        var pos = 0
        var count = 0
        while (pos + 16 < stream.size && count < 120) {
            when {
                stream[pos] == 0x89.toByte() && matchesAt(stream, pos, pngMagic) -> {
                    val png = extractPngAt(stream, pos, stream.size)
                    if (png != null && png.size >= 128) {
                        val fp = imageFingerprint(png)
                        if (seenHashes.add(fp)) {
                            out.add(ExtractedImage("${prefix}_scan_${++count}.png", png))
                        }
                        pos += png.size
                        continue
                    }
                }
                stream[pos] == 0xFF.toByte() && matchesAt(stream, pos, jpgMagic) -> {
                    val jpg = extractJpegAt(stream, pos, stream.size)
                    if (jpg != null && jpg.size >= 256) {
                        val fp = imageFingerprint(jpg)
                        if (seenHashes.add(fp)) {
                            out.add(ExtractedImage("${prefix}_scan_${++count}.jpg", jpg))
                        }
                        pos += jpg.size
                        continue
                    }
                }
            }
            pos++
        }
    }

    private fun extractPngAt(buf: ByteArray, start: Int, limit: Int): ByteArray? {
        // Walk PNG chunks until IEND
        var pos = start + 8
        while (pos + 12 <= limit) {
            val chunkLen = ((buf[pos].toInt() and 0xFF) shl 24) or
                ((buf[pos + 1].toInt() and 0xFF) shl 16) or
                ((buf[pos + 2].toInt() and 0xFF) shl 8) or
                (buf[pos + 3].toInt() and 0xFF)
            if (chunkLen < 0 || pos + 12L + chunkLen > limit.toLong()) return null
            val isIend = buf[pos + 4] == 'I'.code.toByte() &&
                buf[pos + 5] == 'E'.code.toByte() &&
                buf[pos + 6] == 'N'.code.toByte() &&
                buf[pos + 7] == 'D'.code.toByte()
            pos += 12 + chunkLen
            if (isIend) return buf.copyOfRange(start, pos)
        }
        return null
    }

    private fun extractJpegAt(buf: ByteArray, start: Int, limit: Int): ByteArray? {
        // Walk JPEG segments cleanly (skips false FF D9 inside APP/EXIF metadata!)
        if (start + 4 > limit || buf[start] != 0xFF.toByte() || buf[start + 1] != 0xD8.toByte()) return null
        var pos = start + 2
        while (pos + 2 <= limit) {
            if (buf[pos] != 0xFF.toByte()) return null
            while (pos < limit && buf[pos] == 0xFF.toByte()) pos++
            if (pos >= limit) return null
            val marker = buf[pos].toInt() and 0xFF
            pos++
            if (marker == 0xD9) return buf.copyOfRange(start, pos)
            if (marker == 0xDA) {
                // Start of Scan: scan entropy-coded data for unescaped FF D9 (skipping FF 00 & RST0..7)
                while (pos + 1 < limit) {
                    if (buf[pos] == 0xFF.toByte()) {
                        val next = buf[pos + 1].toInt() and 0xFF
                        if (next == 0xD9) return buf.copyOfRange(start, pos + 2)
                        if (next == 0x00 || next in 0xD0..0xD7 || next == 0xFF) {
                            pos += if (next == 0xFF) 1 else 2
                            continue
                        }
                    }
                    pos++
                }
                return null
            }
            if (marker in 0xD0..0xD8 || marker == 0x01) continue
            if (pos + 2 > limit) return null
            val segLen = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > limit) return null
            pos += segLen
        }
        return null
    }

    // ============================================================================================
    // 2. RTF Parser (for .rtf and RTF-saved-as-.doc files)
    // ============================================================================================

    private data class RtfState(
        var bold: Boolean = false,
        var italic: Boolean = false,
        var underline: Boolean = false,
        var fontSizePt: Float = 10.5f,
        var colorIndex: Int = 0,
        var alignment: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL,
        var uc: Int = 1,
        var skipGroup: Boolean = false,
        var inPict: Boolean = false,
        var inTable: Boolean = false,
        var pictKind: String = "",
        var picWGoal: Int = 0,
        var picHGoal: Int = 0,
        var picScaleX: Int = 100,
        var picScaleY: Int = 100
    )

    private fun parseRtfDoc(bytes: ByteArray): ParsedDocx {
        val src = String(bytes, StandardCharsets.ISO_8859_1)
        val len = src.length
        val colorTable = mutableListOf(COLOR_BLACK)
        var defaultCharset: Charset = charsetForCodePage(936)

        // Pre-scan codepage (\ansicpgN) and font charset (\fcharset134 -> GB18030) and \colortbl
        Regex("""\\ansicpg(\d+)""").find(src.take(4096))?.groupValues?.get(1)?.toIntOrNull()?.let { cp ->
            defaultCharset = charsetForCodePage(cp)
        }
        if (src.take(8192).contains("\\fcharset134")) {
            defaultCharset = charsetForCodePage(936)
        }
        parseRtfColorTable(src, colorTable)

        val blocks = mutableListOf<DocxBlock>()
        var curElements = mutableListOf<InlineElement>()
        var curText = StringBuilder()
        var curBold = false
        var curItalic = false
        var curUnderline = false
        var curSize = 10.5f
        var curColor = COLOR_BLACK
        var curAlign = Layout.Alignment.ALIGN_NORMAL

        val tableRows = mutableListOf<List<TableCell>>()
        var curRowCells = mutableListOf<TableCell>()
        var curCellParas = mutableListOf<DocxBlock.Paragraph>()

        val hexBuf = ByteArrayOutputStream()
        var pictHex = StringBuilder()
        var mediaCount = 0

        val stack = ArrayDeque<RtfState>()
        var state = RtfState()

        fun flushRun() {
            if (curText.isEmpty()) return
            curElements.add(
                InlineElement.TextRun(
                    text = curText.toString(),
                    fontSizePt = curSize,
                    bold = curBold,
                    italic = curItalic,
                    underline = curUnderline,
                    color = curColor
                )
            )
            curText = StringBuilder()
        }

        fun syncStyleFromState() {
            val col = colorTable.getOrElse(state.colorIndex) { COLOR_BLACK }
            if (curText.isNotEmpty() &&
                (curBold != state.bold || curItalic != state.italic || curUnderline != state.underline ||
                    curSize != state.fontSizePt || curColor != col)
            ) {
                flushRun()
            }
            curBold = state.bold
            curItalic = state.italic
            curUnderline = state.underline
            curSize = state.fontSizePt
            curColor = col
            curAlign = state.alignment
        }

        fun flushHexBytes() {
            if (hexBuf.size() == 0) return
            val decoded = String(hexBuf.toByteArray(), defaultCharset)
            hexBuf.reset()
            if (!state.skipGroup && !state.inPict) {
                syncStyleFromState()
                curText.append(decoded)
            }
        }

        fun flushTable() {
            if (curCellParas.isNotEmpty()) {
                curRowCells.add(TableCell(curCellParas.toList(), 1))
                curCellParas = mutableListOf()
            }
            if (curRowCells.isNotEmpty()) {
                tableRows.add(curRowCells.toList())
                curRowCells = mutableListOf()
            }
            if (tableRows.isNotEmpty()) {
                blocks.add(DocxBlock.Table(tableRows.toList()))
                tableRows.clear()
            }
        }

        fun finishParagraph(inTable: Boolean) {
            flushHexBytes()
            flushRun()
            val para = DocxBlock.Paragraph(
                alignment = curAlign,
                spaceAfterPt = 5f,
                elements = curElements.toList()
            )
            curElements = mutableListOf()
            if (inTable) {
                curCellParas.add(para)
            } else {
                flushTable()
                blocks.add(para)
            }
        }

        val skipDestinations = setOf(
            "fonttbl", "colortbl", "stylesheet", "info", "header", "headerl", "headerr", "headerf",
            "footer", "footerl", "footerr", "footerf", "footnote", "xe", "tc", "rxe", "bkmkstart",
            "bkmkend", "listtable", "listoverridetable", "revtbl", "rsidtbl", "generator", "themedata",
            "colorschememapping", "latentstyles", "datastore", "xmlnstbl", "mmathPr", "fldinst",
            "nonshppict", "objdata", "objclass", "blipuid", "picprop"
        )

        var i = 0
        var ignorableStar = false
        var skipFallbackChars = 0

        while (i < len) {
            val c = src[i]
            when (c) {
                '{' -> {
                    flushHexBytes()
                    stack.addLast(state.copy())
                    ignorableStar = false
                    i++
                }

                '}' -> {
                    flushHexBytes()
                    val parentInPict = stack.lastOrNull()?.inPict == true
                    if (state.inPict && !parentInPict && pictHex.isNotEmpty() && !state.skipGroup) {
                        val rawImg = decodeHexString(pictHex.toString())
                        val imgBytes = normalizeRtfPictBytes(rawImg, state.pictKind)
                        if (imgBytes != null) {
                            flushRun()
                            val wPt = if (state.picWGoal > 0) (state.picWGoal * (state.picScaleX / 100f)) / 20f else null
                            val hPt = if (state.picHGoal > 0) (state.picHGoal * (state.picScaleY / 100f)) / 20f else null
                            curElements.add(InlineElement.ImageRun("rtf_img_${++mediaCount}.img", imgBytes, wPt, hPt))
                        }
                        pictHex = StringBuilder()
                    }
                    state = if (stack.isNotEmpty()) stack.removeLast() else RtfState()
                    ignorableStar = false
                    i++
                }

                '\\' -> {
                    i++
                    if (i >= len) break
                    val next = src[i]
                    if (next == '\'') {
                        // Hex escaped byte \'xx
                        if (i + 2 < len) {
                            val hexVal = src.substring(i + 1, i + 3).toIntOrNull(16)
                            i += 3
                            if (skipFallbackChars > 0) {
                                skipFallbackChars--
                            } else if (hexVal != null && !state.skipGroup && !state.inPict) {
                                hexBuf.write(hexVal)
                            }
                        } else {
                            i++
                        }
                    } else if (!next.isLetter()) {
                        flushHexBytes()
                        i++
                        when (next) {
                            '*' -> ignorableStar = true
                            '\\', '{', '}' -> {
                                if (skipFallbackChars > 0) {
                                    skipFallbackChars--
                                } else if (!state.skipGroup && !state.inPict) {
                                    syncStyleFromState()
                                    curText.append(next)
                                }
                            }
                            '~' -> if (!state.skipGroup && !state.inPict) { syncStyleFromState(); curText.append(' ') }
                            '-' -> Unit
                            '_' -> if (!state.skipGroup && !state.inPict) { syncStyleFromState(); curText.append('-') }
                            '\n', '\r' -> if (!state.skipGroup) finishParagraph(state.inTable)
                        }
                    } else {
                        flushHexBytes()
                        val wordStart = i
                        while (i < len && src[i].isLetter()) i++
                        val word = src.substring(wordStart, i)
                        val numStart = i
                        if (i < len && (src[i] == '-' || src[i].isDigit())) {
                            i++
                            while (i < len && src[i].isDigit()) i++
                        }
                        val param = if (i > numStart) src.substring(numStart, i).toIntOrNull() else null
                        if (i < len && src[i] == ' ') i++ // optional control word delimiter space

                        if (ignorableStar) {
                            ignorableStar = false
                            // Keep shppict (preferred picture container), skip all other \* destinations!
                            if (word != "shppict") {
                                state.skipGroup = true
                                continue
                            }
                        }

                        if (word in skipDestinations) {
                            state.skipGroup = true
                            continue
                        }
                        if (state.skipGroup) continue

                        when (word) {
                            "pict" -> {
                                state.inPict = true
                                pictHex = StringBuilder()
                            }
                            "pngblip" -> if (state.inPict) state.pictKind = "png"
                            "jpegblip" -> if (state.inPict) state.pictKind = "jpeg"
                            "dibitmap" -> if (state.inPict) state.pictKind = "dib"
                            "wmetafile" -> if (state.inPict) state.pictKind = "wmf"
                            "emfblip" -> if (state.inPict) state.pictKind = "emf"
                            "picwgoal" -> if (state.inPict && param != null) state.picWGoal = param
                            "pichgoal" -> if (state.inPict && param != null) state.picHGoal = param
                            "picscalex" -> if (state.inPict && param != null && param > 0) state.picScaleX = param
                            "picscaley" -> if (state.inPict && param != null && param > 0) state.picScaleY = param
                            "b" -> state.bold = (param ?: 1) != 0
                            "i" -> state.italic = (param ?: 1) != 0
                            "ul" -> state.underline = (param ?: 1) != 0
                            "ulnone" -> state.underline = false
                            "fs" -> if (param != null && param in 12..144) state.fontSizePt = (param / 2f).coerceIn(7f, 36f)
                            "cf" -> if (param != null && param >= 0) state.colorIndex = param
                            "plain" -> {
                                state.bold = false; state.italic = false; state.underline = false
                                state.fontSizePt = 10.5f; state.colorIndex = 0
                            }
                            "pard" -> {
                                state.alignment = Layout.Alignment.ALIGN_NORMAL
                                state.inTable = false
                            }
                            "ql", "qj" -> state.alignment = Layout.Alignment.ALIGN_NORMAL
                            "qc" -> state.alignment = Layout.Alignment.ALIGN_CENTER
                            "qr" -> state.alignment = Layout.Alignment.ALIGN_OPPOSITE
                            "intbl" -> state.inTable = true
                            "uc" -> if (param != null && param >= 0) state.uc = param
                            "u" -> {
                                if (param != null && !state.inPict) {
                                    val code = if (param < 0) param + 65536 else param
                                    if (code in 0x20..0xFFFF) {
                                        syncStyleFromState()
                                        curText.append(code.toChar())
                                    }
                                    skipFallbackChars = state.uc
                                }
                            }
                            "par" -> finishParagraph(state.inTable)
                            "line" -> if (!state.inPict) { syncStyleFromState(); curText.append('\n') }
                            "tab" -> if (!state.inPict) { syncStyleFromState(); curText.append("    ") }
                            "page" -> {
                                flushRun()
                                if (curElements.isNotEmpty()) {
                                    finishParagraph(false)
                                } else {
                                    flushTable()
                                }
                                blocks.add(DocxBlock.PageBreak)
                            }
                            "cell" -> {
                                flushRun()
                                curCellParas.add(DocxBlock.Paragraph(alignment = curAlign, elements = curElements.toList()))
                                curElements = mutableListOf()
                                curRowCells.add(TableCell(curCellParas.toList(), 1))
                                curCellParas = mutableListOf()
                            }
                            "row" -> {
                                if (curCellParas.isNotEmpty() || curElements.isNotEmpty() || curText.isNotEmpty()) {
                                    flushRun()
                                    if (curElements.isNotEmpty()) {
                                        curCellParas.add(DocxBlock.Paragraph(alignment = curAlign, elements = curElements.toList()))
                                        curElements = mutableListOf()
                                    }
                                    if (curCellParas.isNotEmpty()) {
                                        curRowCells.add(TableCell(curCellParas.toList(), 1))
                                        curCellParas = mutableListOf()
                                    }
                                }
                                if (curRowCells.isNotEmpty()) {
                                    tableRows.add(curRowCells.toList())
                                    curRowCells = mutableListOf()
                                }
                            }
                            "emdash" -> if (!state.inPict) { syncStyleFromState(); curText.append('—') }
                            "endash" -> if (!state.inPict) { syncStyleFromState(); curText.append('–') }
                            "lquote" -> if (!state.inPict) { syncStyleFromState(); curText.append('‘') }
                            "rquote" -> if (!state.inPict) { syncStyleFromState(); curText.append('’') }
                            "ldblquote" -> if (!state.inPict) { syncStyleFromState(); curText.append('“') }
                            "rdblquote" -> if (!state.inPict) { syncStyleFromState(); curText.append('”') }
                            "bullet" -> if (!state.inPict) { syncStyleFromState(); curText.append('•') }
                        }
                    }
                }

                '\r', '\n' -> {
                    i++
                }

                else -> {
                    if (skipFallbackChars > 0) {
                        skipFallbackChars--
                    } else if (state.inPict && !state.skipGroup) {
                        if (c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F') {
                            pictHex.append(c)
                        }
                    } else if (!state.skipGroup) {
                        flushHexBytes()
                        syncStyleFromState()
                        curText.append(c)
                    }
                    i++
                }
            }
        }

        flushHexBytes()
        flushRun()
        if (curElements.isNotEmpty()) {
            blocks.add(DocxBlock.Paragraph(alignment = curAlign, elements = curElements.toList()))
        }
        flushTable()

        return ParsedDocx(
            blocks = blocks,
            mediaCount = mediaCount,
            extractedTextChars = countTextCharsInBlocks(blocks)
        )
    }

    private fun parseRtfColorTable(src: String, out: MutableList<Int>) {
        val idx = src.indexOf("\\colortbl")
        if (idx < 0) return
        val end = src.indexOf('}', idx)
        if (end <= idx) return
        val body = src.substring(idx + 9, end)
        val entries = body.split(';')
        val rgbRegex = Regex("""\\red(\d+)\\green(\d+)\\blue(\d+)""")
        for (e in entries) {
            val m = rgbRegex.find(e)
            if (m != null) {
                val r = m.groupValues[1].toInt().coerceIn(0, 255)
                val g = m.groupValues[2].toInt().coerceIn(0, 255)
                val b = m.groupValues[3].toInt().coerceIn(0, 255)
                out.add(
                    if (r > 245 && g > 245 && b > 245) COLOR_BLACK
                    else (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                )
            } else if (e.isNotEmpty()) {
                out.add(COLOR_BLACK)
            }
        }
    }

    private fun normalizeRtfPictBytes(raw: ByteArray, kind: String): ByteArray? {
        if (raw.size < 16) return null
        return when {
            isDirectRasterImage(raw) -> raw
            kind == "dib" -> wrapDibAsBmp(raw)
            kind == "wmf" -> extractBitmapFromWmf(raw)
            kind == "emf" -> extractBitmapFromEmf(raw)
            else -> wrapDibAsBmp(raw) ?: extractBitmapFromWmf(raw) ?: extractBitmapFromEmf(raw)
        }
    }

    // ============================================================================================
    // 3. Word 2003 XML (<w:wordDocument>) Parser
    // ============================================================================================

    private fun parseWord2003Xml(bytes: ByteArray): ParsedDocx {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))

        // Index all <w:binData w:name="..."> embedded base64 images
        val binDataMap = linkedMapOf<String, ByteArray>()
        val allNodes = doc.getElementsByTagName("*")
        for (i in 0 until allNodes.length) {
            val el = allNodes.item(i) as? Element ?: continue
            if (xmlLocalName(el) == "binData") {
                val name = xmlAttr(el, "name")
                val b64 = el.textContent.orEmpty().trim()
                if (b64.isNotEmpty()) {
                    val decoded = runCatching { Base64.getMimeDecoder().decode(b64) }.getOrNull()
                    if (decoded != null && decoded.size >= 16) {
                        val normalized = normalizeUnknownImageBytes(decoded)
                        if (normalized != null && name.isNotEmpty()) {
                            binDataMap[name] = normalized
                        }
                    }
                }
            }
        }

        val blocks = mutableListOf<DocxBlock>()
        val bodyEl = findFirstXmlElement(doc.documentElement, "body") ?: doc.documentElement
        collectWord2003Blocks(bodyEl, binDataMap, blocks)

        val mediaCount = countImagesInBlocks(blocks)
        return ParsedDocx(
            blocks = blocks,
            mediaCount = mediaCount,
            extractedTextChars = countTextCharsInBlocks(blocks)
        )
    }

    private fun collectWord2003Blocks(
        container: Node,
        binDataMap: Map<String, ByteArray>,
        out: MutableList<DocxBlock>
    ) {
        val children = container.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            when (xmlLocalName(child)) {
                "sect", "sub-section", "sdt", "sdtContent", "txbxContent" -> {
                    collectWord2003Blocks(child, binDataMap, out)
                }
                "p" -> out.add(parseWord2003Paragraph(child, binDataMap))
                "tbl" -> {
                    val tbl = parseWord2003Table(child, binDataMap)
                    if (tbl.rows.isNotEmpty()) out.add(tbl)
                }
            }
        }
    }

    private fun parseWord2003Paragraph(pEl: Element, binDataMap: Map<String, ByteArray>): DocxBlock.Paragraph {
        var alignment = Layout.Alignment.ALIGN_NORMAL
        var pageBreakBefore = false
        findDirectXmlChild(pEl, "pPr")?.let { pPr ->
            findDirectXmlChild(pPr, "jc")?.let { jc ->
                alignment = when (xmlAttr(jc, "val").lowercase()) {
                    "center" -> Layout.Alignment.ALIGN_CENTER
                    "right", "end" -> Layout.Alignment.ALIGN_OPPOSITE
                    else -> Layout.Alignment.ALIGN_NORMAL
                }
            }
            if (findDirectXmlChild(pPr, "pageBreakBefore") != null) pageBreakBefore = true
        }

        val elements = mutableListOf<InlineElement>()
        val children = pEl.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            when (xmlLocalName(child)) {
                "r" -> parseWord2003Run(child, binDataMap, elements)
                "hlink", "fldSimple" -> {
                    val sub = child.childNodes
                    for (j in 0 until sub.length) {
                        val sr = sub.item(j) as? Element ?: continue
                        if (xmlLocalName(sr) == "r") parseWord2003Run(sr, binDataMap, elements)
                    }
                }
            }
        }

        return DocxBlock.Paragraph(
            alignment = alignment,
            pageBreakBefore = pageBreakBefore,
            elements = elements
        )
    }

    private fun parseWord2003Run(
        rEl: Element,
        binDataMap: Map<String, ByteArray>,
        out: MutableList<InlineElement>
    ) {
        var fontSize = 10.5f
        var bold = false
        var italic = false
        var underline = false
        var color = COLOR_BLACK

        findDirectXmlChild(rEl, "rPr")?.let { rPr ->
            findDirectXmlChild(rPr, "b")?.let { b ->
                val v = xmlAttr(b, "val")
                bold = v != "0" && !v.equals("false", ignoreCase = true) && !v.equals("off", ignoreCase = true)
            }
            findDirectXmlChild(rPr, "i")?.let { itEl ->
                val v = xmlAttr(itEl, "val")
                italic = v != "0" && !v.equals("false", ignoreCase = true) && !v.equals("off", ignoreCase = true)
            }
            findDirectXmlChild(rPr, "u")?.let { u ->
                val v = xmlAttr(u, "val")
                underline = !v.equals("none", ignoreCase = true)
            }
            findDirectXmlChild(rPr, "sz")?.let { sz ->
                xmlAttr(sz, "val").toFloatOrNull()?.let { fontSize = (it / 2f).coerceIn(7f, 36f) }
            }
            findDirectXmlChild(rPr, "color")?.let { col ->
                val hex = xmlAttr(col, "val")
                if (hex.length == 6 && !hex.equals("auto", ignoreCase = true)) {
                    hex.toIntOrNull(16)?.let { rgb -> color = (0xFF shl 24) or rgb }
                }
            }
        }

        val children = rEl.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            when (xmlLocalName(child)) {
                "t" -> {
                    val txt = child.textContent.orEmpty()
                    if (txt.isNotEmpty()) {
                        out.add(InlineElement.TextRun(txt, fontSize, bold, italic, underline, color))
                    }
                }
                "tab" -> out.add(InlineElement.TextRun("    ", fontSize, bold, italic, underline, color))
                "br" -> {
                    if (xmlAttr(child, "type").equals("page", ignoreCase = true)) {
                        out.add(InlineElement.PageBreak)
                    } else {
                        out.add(InlineElement.TextRun("\n", fontSize, bold, italic, underline, color))
                    }
                }
                "pict" -> {
                    var added = false
                    val subNodes = child.getElementsByTagName("*")
                    for (j in 0 until subNodes.length) {
                        val sub = subNodes.item(j) as? Element ?: continue
                        if (xmlLocalName(sub) == "imagedata") {
                            val srcRef = xmlAttr(sub, "src")
                            val imgBytes = binDataMap[srcRef]
                            if (imgBytes != null) {
                                out.add(InlineElement.ImageRun(srcRef, imgBytes, null, null))
                                added = true
                            }
                        }
                    }
                    if (!added) {
                        // Fallback: inline binData inside <w:pict>
                        for (j in 0 until subNodes.length) {
                            val sub = subNodes.item(j) as? Element ?: continue
                            if (xmlLocalName(sub) == "binData") {
                                val name = xmlAttr(sub, "name")
                                binDataMap[name]?.let {
                                    out.add(InlineElement.ImageRun(name, it, null, null))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun parseWord2003Table(tblEl: Element, binDataMap: Map<String, ByteArray>): DocxBlock.Table {
        val rows = mutableListOf<List<TableCell>>()
        val children = tblEl.childNodes
        for (i in 0 until children.length) {
            val tr = children.item(i) as? Element ?: continue
            if (xmlLocalName(tr) != "tr") continue
            val cells = mutableListOf<TableCell>()
            val trChildren = tr.childNodes
            for (j in 0 until trChildren.length) {
                val tc = trChildren.item(j) as? Element ?: continue
                if (xmlLocalName(tc) != "tc") continue
                val gridSpan = findDirectXmlChild(tc, "tcPr")
                    ?.let { findDirectXmlChild(it, "gridSpan") }
                    ?.let { xmlAttr(it, "val").toIntOrNull() }
                    ?: 1
                val cellBlocks = mutableListOf<DocxBlock>()
                collectWord2003Blocks(tc, binDataMap, cellBlocks)
                cells.add(TableCell(cellBlocks.filterIsInstance<DocxBlock.Paragraph>(), gridSpan))
            }
            if (cells.isNotEmpty()) rows.add(cells)
        }
        return DocxBlock.Table(rows)
    }

    // ============================================================================================
    // 4. MHTML & HTML Saved-as-.doc Parser
    // ============================================================================================

    private fun parseMhtmlDoc(bytes: ByteArray): ParsedDocx {
        val raw = String(bytes, StandardCharsets.ISO_8859_1)
        val boundaryMatch = Regex("""boundary\s*=\s*"?([^"\r\n;]+)"?""", RegexOption.IGNORE_CASE).find(raw.take(2048))
        val boundary = boundaryMatch?.groupValues?.get(1)?.trim()
            ?: return parseHtmlDoc(bytes, emptyMap())

        val delimiter = "--$boundary"
        val parts = raw.split(delimiter)
        var mainHtmlBytes: ByteArray? = null
        var mainHtmlCharset: Charset? = null
        val imageResources = linkedMapOf<String, ByteArray>()

        for (part in parts) {
            val trimmed = part.trimStart('\r', '\n')
            if (trimmed.isEmpty() || trimmed.startsWith("--")) continue
            val sepIdx = trimmed.indexOf("\r\n\r\n").let { if (it >= 0) it else trimmed.indexOf("\n\n") }
            if (sepIdx < 0) continue
            val headerSepLen = if (trimmed.startsWith("\r\n\r\n", sepIdx)) 4 else 2
            val headerText = trimmed.substring(0, sepIdx)
            val bodyText = trimmed.substring(sepIdx + headerSepLen)

            val contentType = extractMimeHeader(headerText, "Content-Type").lowercase()
            val transferEnc = extractMimeHeader(headerText, "Content-Transfer-Encoding").lowercase()
            val contentLoc = extractMimeHeader(headerText, "Content-Location").trim()
            val contentId = extractMimeHeader(headerText, "Content-ID").trim().removeSurrounding("<", ">")

            val decodedBytes = when {
                "base64" in transferEnc -> runCatching {
                    Base64.getMimeDecoder().decode(bodyText.replace(Regex("\\s+"), ""))
                }.getOrNull() ?: continue
                "quoted-printable" in transferEnc -> decodeQuotedPrintable(bodyText)
                else -> bodyText.toByteArray(StandardCharsets.ISO_8859_1)
            }

            if (contentType.startsWith("image/")) {
                val normalized = normalizeUnknownImageBytes(decodedBytes) ?: continue
                if (contentLoc.isNotEmpty()) {
                    imageResources[contentLoc] = normalized
                    imageResources[contentLoc.substringAfterLast('/')] = normalized
                }
                if (contentId.isNotEmpty()) {
                    imageResources["cid:$contentId"] = normalized
                    imageResources[contentId] = normalized
                }
            } else if (mainHtmlBytes == null && (contentType.contains("text/html") || contentType.contains("application/xhtml"))) {
                mainHtmlBytes = decodedBytes
                val csMatch = Regex("""charset\s*=\s*"?([^"\s;]+)"?""", RegexOption.IGNORE_CASE).find(contentType)
                mainHtmlCharset = csMatch?.groupValues?.get(1)?.let { resolveCharset(it) }
            }
        }

        if (mainHtmlBytes != null) {
            return parseHtmlDoc(mainHtmlBytes, imageResources, mainHtmlCharset)
        }
        if (imageResources.isNotEmpty()) {
            val blocks = imageResources.entries.distinctBy { imageFingerprint(it.value) }.map { (k, v) ->
                DocxBlock.Paragraph(
                    alignment = Layout.Alignment.ALIGN_CENTER,
                    elements = listOf(InlineElement.ImageRun(k, v, null, null))
                )
            }
            return ParsedDocx(blocks, blocks.size, 0)
        }
        return parsePlainTextDoc(bytes)
    }

    private fun parseHtmlDoc(
        bytes: ByteArray,
        resources: Map<String, ByteArray>,
        forcedCharset: Charset? = null
    ): ParsedDocx {
        val probe = String(bytes, 0, bytes.size.coerceAtMost(4096), StandardCharsets.ISO_8859_1)
        val metaCharset = Regex("""charset\s*=\s*["']?([a-zA-Z0-9._-]+)""", RegexOption.IGNORE_CASE)
            .find(probe)?.groupValues?.get(1)?.let { resolveCharset(it) }
        val charset = forcedCharset ?: metaCharset ?: detectTextCharset(bytes)
        var html = String(bytes, charset)

        // Strip comments, <head>, <style>, <script>, <xml> blocks
        html = html
            .replace(Regex("<!--[\\s\\S]*?-->"), "")
            .replace(Regex("<(head|style|script|xml|title)[^>]*>[\\s\\S]*?</\\1>", RegexOption.IGNORE_CASE), "")

        val blocks = mutableListOf<DocxBlock>()
        var mediaCount = 0

        // Extract top-level tables vs non-table HTML segments
        val tableRegex = Regex("<table[^>]*>[\\s\\S]*?</table>", RegexOption.IGNORE_CASE)
        var cursor = 0
        for (match in tableRegex.findAll(html)) {
            if (match.range.first > cursor) {
                mediaCount += parseHtmlFragmentToBlocks(html.substring(cursor, match.range.first), resources, blocks)
            }
            val (tbl, tblImgs) = parseHtmlTable(match.value, resources)
            if (tbl.rows.isNotEmpty()) {
                blocks.add(tbl)
                mediaCount += tblImgs
            }
            cursor = match.range.last + 1
        }
        if (cursor < html.length) {
            mediaCount += parseHtmlFragmentToBlocks(html.substring(cursor), resources, blocks)
        }

        // Fallback: if HTML had resources (images) that weren't matched by src, append them
        if (mediaCount == 0 && resources.isNotEmpty()) {
            val unique = resources.entries.distinctBy { imageFingerprint(it.value) }
            for ((k, v) in unique) {
                blocks.add(
                    DocxBlock.Paragraph(
                        alignment = Layout.Alignment.ALIGN_CENTER,
                        elements = listOf(InlineElement.ImageRun(k, v, null, null))
                    )
                )
                mediaCount++
            }
        }

        return ParsedDocx(
            blocks = blocks,
            mediaCount = mediaCount,
            extractedTextChars = countTextCharsInBlocks(blocks)
        )
    }

    private fun parseHtmlFragmentToBlocks(
        fragment: String,
        resources: Map<String, ByteArray>,
        outBlocks: MutableList<DocxBlock>
    ): Int {
        var addedImgs = 0
        // Normalize block tags into paragraph split markers while preserving headings & images
        val tokenRegex = Regex(
            """<(h[1-6]|p|div|li|br|img)\b([^>]*)>|</(h[1-6]|p|div|li)>""",
            RegexOption.IGNORE_CASE
        )

        var curElems = mutableListOf<InlineElement>()
        var curAlign = Layout.Alignment.ALIGN_NORMAL
        var curSize = 10.5f
        var curBold = false

        fun flushPara() {
            val cleaned = curElems.filter {
                (it is InlineElement.TextRun && it.text.isNotBlank()) || it is InlineElement.ImageRun
            }
            if (cleaned.isNotEmpty()) {
                outBlocks.add(DocxBlock.Paragraph(alignment = curAlign, elements = cleaned))
            }
            curElems = mutableListOf()
        }

        fun appendPlainHtmlText(rawSlice: String) {
            val stripped = decodeHtmlEntities(rawSlice.replace(Regex("<[^>]+>"), ""))
                .replace(Regex("[ \\t\\r\\n]+"), " ")
            if (stripped.isNotBlank()) {
                curElems.add(InlineElement.TextRun(stripped.trim(), fontSizePt = curSize, bold = curBold))
            }
        }

        var pos = 0
        for (m in tokenRegex.findAll(fragment)) {
            if (m.range.first > pos) {
                appendPlainHtmlText(fragment.substring(pos, m.range.first))
            }
            val openTag = m.groupValues[1].lowercase()
            val attrs = m.groupValues[2]
            val closeTag = m.groupValues[3].lowercase()

            when {
                openTag == "br" -> curElems.add(InlineElement.TextRun("\n", fontSizePt = curSize, bold = curBold))
                openTag == "img" -> {
                    val srcAttr = Regex("""src\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                        .find(attrs)?.groupValues?.get(1)?.let { decodeHtmlEntities(it) }.orEmpty()
                    val imgBytes = resolveHtmlImage(srcAttr, resources)
                    if (imgBytes != null) {
                        curElems.add(InlineElement.ImageRun("html_img_${++addedImgs}.img", imgBytes, null, null))
                    }
                }
                openTag.startsWith("h") -> {
                    flushPara()
                    curAlign = parseHtmlAlign(attrs)
                    curBold = true
                    curSize = when (openTag) {
                        "h1" -> 16f
                        "h2" -> 14f
                        "h3" -> 12.5f
                        else -> 11.5f
                    }
                }
                openTag in listOf("p", "div", "li") -> {
                    flushPara()
                    curAlign = parseHtmlAlign(attrs)
                    curBold = false
                    curSize = 10.5f
                }
                closeTag.isNotEmpty() -> {
                    flushPara()
                    curAlign = Layout.Alignment.ALIGN_NORMAL
                    curBold = false
                    curSize = 10.5f
                }
            }
            pos = m.range.last + 1
        }
        if (pos < fragment.length) {
            appendPlainHtmlText(fragment.substring(pos))
        }
        flushPara()
        return addedImgs
    }

    private fun parseHtmlTable(tableHtml: String, resources: Map<String, ByteArray>): Pair<DocxBlock.Table, Int> {
        val rows = mutableListOf<List<TableCell>>()
        var imgCount = 0
        val trRegex = Regex("<tr[^>]*>([\\s\\S]*?)</tr>", RegexOption.IGNORE_CASE)
        val tdRegex = Regex("<(td|th)([^>]*)>([\\s\\S]*?)</\\1>", RegexOption.IGNORE_CASE)

        for (trMatch in trRegex.findAll(tableHtml)) {
            val cells = mutableListOf<TableCell>()
            for (tdMatch in tdRegex.findAll(trMatch.groupValues[1])) {
                val attrs = tdMatch.groupValues[2]
                val inner = tdMatch.groupValues[3]
                val colspan = Regex("""colspan\s*=\s*["']?(\d+)""", RegexOption.IGNORE_CASE)
                    .find(attrs)?.groupValues?.get(1)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                val cellBlocks = mutableListOf<DocxBlock>()
                imgCount += parseHtmlFragmentToBlocks(inner, resources, cellBlocks)
                val paras = cellBlocks.filterIsInstance<DocxBlock.Paragraph>()
                cells.add(TableCell(paras, colspan))
            }
            if (cells.isNotEmpty()) rows.add(cells)
        }
        return DocxBlock.Table(rows) to imgCount
    }

    private fun resolveHtmlImage(src: String, resources: Map<String, ByteArray>): ByteArray? {
        if (src.isBlank()) return null
        if (src.startsWith("data:image/", ignoreCase = true)) {
            val comma = src.indexOf(',')
            if (comma > 0 && src.substring(0, comma).contains("base64", ignoreCase = true)) {
                val raw = runCatching {
                    Base64.getMimeDecoder().decode(src.substring(comma + 1).replace(Regex("\\s+"), ""))
                }.getOrNull() ?: return null
                return normalizeUnknownImageBytes(raw)
            }
        }
        resources[src]?.let { return it }
        val fileName = src.substringAfterLast('/').substringBefore('?')
        resources[fileName]?.let { return it }
        return resources.entries.firstOrNull { (k, _) ->
            k.endsWith(fileName, ignoreCase = true) || src.endsWith(k, ignoreCase = true)
        }?.value
    }

    private fun parseHtmlAlign(attrs: String): Layout.Alignment {
        val lower = attrs.lowercase()
        return when {
            "center" in lower -> Layout.Alignment.ALIGN_CENTER
            "right" in lower -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_NORMAL
        }
    }

    private fun decodeHtmlEntities(input: String): String {
        val numeric = Regex("&#(x?[0-9a-fA-F]+);").replace(input) { m ->
            val v = m.groupValues[1]
            val code = if (v.startsWith("x", ignoreCase = true)) v.substring(1).toIntOrNull(16) else v.toIntOrNull()
            if (code != null && code in 1..0x10FFFF) String(Character.toChars(code)) else m.value
        }
        return numeric
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&times;", "×")
            .replace("&divide;", "÷")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace("&ldquo;", "“")
            .replace("&rdquo;", "”")
    }

    private fun extractMimeHeader(headers: String, name: String): String {
        val lines = headers.split(Regex("\r?\n"))
        val prefix = "$name:"
        val sb = StringBuilder()
        var collecting = false
        for (line in lines) {
            if (!collecting) {
                if (line.startsWith(prefix, ignoreCase = true)) {
                    sb.append(line.substring(prefix.length).trim())
                    collecting = true
                }
            } else {
                if (line.startsWith(" ") || line.startsWith("\t")) {
                    sb.append(' ').append(line.trim())
                } else {
                    break
                }
            }
        }
        return sb.toString()
    }

    private fun decodeQuotedPrintable(input: String): ByteArray {
        val out = ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (c == '=') {
                if (i + 1 < input.length && input[i + 1] == '\r') {
                    i += if (i + 2 < input.length && input[i + 2] == '\n') 3 else 2
                    continue
                }
                if (i + 1 < input.length && input[i + 1] == '\n') {
                    i += 2
                    continue
                }
                if (i + 2 < input.length) {
                    val v = input.substring(i + 1, i + 3).toIntOrNull(16)
                    if (v != null) {
                        out.write(v)
                        i += 3
                        continue
                    }
                }
            }
            out.write(c.code and 0xFF)
            i++
        }
        return out.toByteArray()
    }

    // ============================================================================================
    // 5. Plain Text Fallback & Shared Helpers
    // ============================================================================================

    private fun parsePlainTextDoc(bytes: ByteArray): ParsedDocx {
        val charset = detectTextCharset(bytes)
        val text = String(bytes, charset).removePrefix("\uFEFF")
        return plainTextToParsedDocx(text)
    }

    private fun plainTextToParsedDocx(text: String): ParsedDocx {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val blocks = lines.map { line ->
            DocxBlock.Paragraph(
                elements = if (line.isNotEmpty()) listOf(InlineElement.TextRun(line)) else emptyList()
            )
        }
        return ParsedDocx(
            blocks = blocks,
            mediaCount = 0,
            extractedTextChars = countTextCharsInBlocks(blocks)
        )
    }

    private fun detectTextCharset(bytes: ByteArray): Charset {
        if (bytes.size >= 2) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return StandardCharsets.UTF_16LE
            if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return StandardCharsets.UTF_16BE
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) {
            return StandardCharsets.UTF_8
        }
        return if (isValidUtf8(bytes, bytes.size.coerceAtMost(8192))) {
            StandardCharsets.UTF_8
        } else {
            charsetForCodePage(936)
        }
    }

    private fun decodeLikelyChineseOrAnsi(bytes: ByteArray): String {
        val hasHighBytes = bytes.any { (it.toInt() and 0x80) != 0 }
        return if (hasHighBytes) {
            String(bytes, charsetForCodePage(936))
        } else {
            String(bytes, StandardCharsets.ISO_8859_1)
        }
    }

    private fun isValidUtf8(bytes: ByteArray, limit: Int): Boolean {
        var i = 0
        while (i < limit) {
            val b = bytes[i].toInt() and 0xFF
            when {
                b < 0x80 -> i++
                (b and 0xE0) == 0xC0 -> {
                    if (i + 1 >= limit) return true
                    if ((bytes[i + 1].toInt() and 0xC0) != 0x80) return false
                    i += 2
                }
                (b and 0xF0) == 0xE0 -> {
                    if (i + 2 >= limit) return true
                    if ((bytes[i + 1].toInt() and 0xC0) != 0x80 || (bytes[i + 2].toInt() and 0xC0) != 0x80) return false
                    i += 3
                }
                (b and 0xF8) == 0xF0 -> {
                    if (i + 3 >= limit) return true
                    if ((bytes[i + 1].toInt() and 0xC0) != 0x80 ||
                        (bytes[i + 2].toInt() and 0xC0) != 0x80 ||
                        (bytes[i + 3].toInt() and 0xC0) != 0x80
                    ) return false
                    i += 4
                }
                else -> return false
            }
        }
        return true
    }

    private fun charsetForCodePage(cp: Int): Charset {
        val name = when (cp) {
            936, 54936 -> "GB18030"
            950 -> "Big5"
            932 -> "Shift_JIS"
            949 -> "EUC-KR"
            65001 -> "UTF-8"
            1252 -> "windows-1252"
            else -> "GB18030"
        }
        return resolveCharset(name)
    }

    private fun resolveCharset(name: String): Charset {
        val lower = name.trim().lowercase()
        val mapped = when (lower) {
            "gb2312", "gbk", "gb18030", "cp936", "x-gbk" -> "GB18030"
            "utf8", "utf-8" -> "UTF-8"
            else -> name
        }
        return runCatching { Charset.forName(mapped) }
            .getOrElse { runCatching { Charset.forName("GBK") }.getOrElse { StandardCharsets.UTF_8 } }
    }

    private fun normalizeUnknownImageBytes(raw: ByteArray): ByteArray? {
        if (raw.size < 16) return null
        if (isDirectRasterImage(raw)) return raw
        extractBitmapFromWmf(raw)?.let { return it }
        extractBitmapFromEmf(raw)?.let { return it }
        wrapDibAsBmp(raw)?.let { return it }
        return null
    }

    private fun isDirectRasterImage(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        // JPEG
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) return true
        // PNG
        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) return true
        // BMP
        if (bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte()) return true
        // GIF
        if (bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()) return true
        // WebP (RIFF....WEBP)
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) return true
        return false
    }

    private fun decodeHexString(hex: String): ByteArray {
        val pairs = hex.length / 2
        val out = ByteArray(pairs)
        for (i in 0 until pairs) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            out[i] = if (hi >= 0 && lo >= 0) ((hi shl 4) or lo).toByte() else 0
        }
        return out
    }

    private fun imageFingerprint(bytes: ByteArray): Long {
        val crc = CRC32()
        crc.update(bytes, 0, bytes.size.coerceAtMost(4096))
        if (bytes.size > 4096) {
            crc.update(bytes, bytes.size - 2048, 2048)
        }
        return (bytes.size.toLong() shl 32) xor crc.value
    }

    private fun matchesAt(buf: ByteArray, offset: Int, pattern: ByteArray): Boolean {
        if (offset < 0 || offset + pattern.size > buf.size) return false
        for (i in pattern.indices) {
            if (buf[offset + i] != pattern[i]) return false
        }
        return true
    }

    private fun indexOfBytes(buf: ByteArray, pattern: ByteArray, from: Int, to: Int): Int {
        val end = to.coerceAtMost(buf.size) - pattern.size
        for (i in from.coerceAtLeast(0)..end) {
            if (matchesAt(buf, i, pattern)) return i
        }
        return -1
    }

    private fun writeInt32LE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun xmlLocalName(el: Element): String = el.localName ?: el.nodeName.substringAfter(':')

    private fun findDirectXmlChild(parent: Node, localName: String): Element? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val el = children.item(i) as? Element ?: continue
            if (xmlLocalName(el) == localName) return el
        }
        return null
    }

    private fun findFirstXmlElement(root: Element, localName: String): Element? {
        if (xmlLocalName(root) == localName) return root
        val nodes = root.getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            if (xmlLocalName(el) == localName) return el
        }
        return null
    }

    private fun xmlAttr(el: Element, localAttrName: String): String {
        val attrs = el.attributes
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i)
            val lname = attr.localName ?: attr.nodeName.substringAfter(':')
            if (lname == localAttrName) return attr.nodeValue.orEmpty()
        }
        return ""
    }

    private fun countTextCharsInBlocks(blocks: List<DocxBlock>): Int {
        var total = 0
        for (b in blocks) {
            when (b) {
                is DocxBlock.Paragraph -> {
                    for (e in b.elements) {
                        if (e is InlineElement.TextRun) total += e.text.trim().length
                    }
                }
                is DocxBlock.Table -> {
                    for (row in b.rows) {
                        for (cell in row) {
                            total += countTextCharsInBlocks(cell.paragraphs)
                        }
                    }
                }
                is DocxBlock.PageBreak -> Unit
            }
        }
        return total
    }

    private fun countImagesInBlocks(blocks: List<DocxBlock>): Int {
        var total = 0
        for (b in blocks) {
            when (b) {
                is DocxBlock.Paragraph -> total += b.elements.count { it is InlineElement.ImageRun }
                is DocxBlock.Table -> {
                    for (row in b.rows) {
                        for (cell in row) {
                            total += countImagesInBlocks(cell.paragraphs)
                        }
                    }
                }
                is DocxBlock.PageBreak -> Unit
            }
        }
        return total
    }
}
